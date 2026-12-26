package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.RepositoryUpstream.artifact;
import static de.vptr.nucleus.app.RepositoryUpstream.sha1;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntFunction;

import jakarta.inject.Inject;

import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.fill.Capture;
import de.vptr.nucleus.app.fill.LogCapture;
import de.vptr.nucleus.app.fill.WireClient;
import de.vptr.nucleus.app.store.IndexTables;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;

/**
 * Maven releases and timestamped snapshot files from the request to the upstream and back. First uses stay in the
 * shared database, so each test has artifacts of its own.
 */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RepositoryEndpointTest {

    private static final int LARGEST = 1 << 20;
    private static final int FILLS_PER_CLIENT = 8;
    private static final byte[] CONTENT = randomBytes(1024);
    static final Map<String, String> REFUSED = Map.of("cache-control", "no-store", "content-length", "0");

    @SuppressWarnings("NullAway.Init") // Set by the test resource, see RepositoryUpstream.inject.
    RepositoryUpstream upstream;

    @Inject
    AgroalDataSource dataSource;

    @TestHTTPResource("/")
    URL url;

    private LogCapture log;
    /** Every client of a test, closed after it. */
    private final List<WireClient> clients = new ArrayList<>();

    @BeforeEach
    void open() throws SQLException {
        IndexTables.empty(this.dataSource);
        this.upstream.reset();
        this.log = new LogCapture();
    }

    @AfterEach
    void close() throws IOException, SQLException {
        for (final var client : this.clients) {
            client.close();
        }
        this.clients.clear();
        this.log.close();
        IndexTables.empty(this.dataSource);
    }

    /** A test that needs an untrusted peer replaces the setting. Quarkus believes every peer if it is empty. */
    @Test
    void trustsLoopbackOnlyAsShipped() {
        assertEquals("127.0.0.1,::1/128",
                ConfigProvider.getConfig().getValue("quarkus.http.proxy.trusted-proxies", String.class));
    }

    @Test
    void fetchesOnceAndServesFromTheStore() throws IOException {
        final var file = this.upstream.publishArtifact("one", CONTENT);
        final var client = this.connect();
        client.request("GET", "/maven/" + file);
        client.response().assertComplete(CONTENT);
        assertEquals(List.of("/one/" + file, "/one/" + file + ".sha512", "/one/" + file + ".sha256",
                "/one/" + file + ".sha1"), this.upstream.paths());
        assertEquals("nucleus", this.upstream.requests().getFirst().headers().getFirst("User-Agent"));
        this.upstream.forgetRequests();

        client.request("GET", "/maven/" + file);
        client.response().assertVerified(CONTENT);
        client.request("HEAD", "/maven/" + file);
        assertHeadOf(CONTENT, client.head());
        client.request("GET", "/maven/" + file, "Range: bytes=10-19");
        client.response().assertPart(CONTENT, 10, 20);
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void servesTimestampedSnapshotFile() throws IOException {
        final var file =
                artifact().replace("/1.0/", "/1.0-SNAPSHOT/").replace("-1.0.jar", "-1.0-20261226.101500-3.jar");
        this.upstream.publishArtifact("one", file, CONTENT);
        final var client = this.connect();
        client.request("GET", "/maven/" + file);
        client.response().assertComplete(CONTENT);
    }

    @Test
    void answersHeadThatMisses() throws IOException {
        final var file = this.upstream.publishArtifact("one", CONTENT);
        final var client = this.connect();
        client.request("HEAD", "/maven/" + file);
        assertHeadOf(CONTENT, client.head());
    }

    @ParameterizedTest
    @ValueSource(strings = { ".sha1", ".asc" })
    void passesOnChecksumFilesAndSignatures(final String suffix) throws IOException {
        final var file = artifact() + suffix;
        final var content = ".asc".equals(suffix) ? "-----BEGIN PGP SIGNATURE-----\n" : sha1(CONTENT);
        final var bytes = content.getBytes(StandardCharsets.US_ASCII);
        this.upstream.publish("/one/" + file, bytes, "text/x-upstream");
        final var client = this.connect();
        client.request("GET", "/maven/" + file);
        final var response = client.response();
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(
                Capture.ofContent(Map.of("content-type", "text/x-upstream", "content-length",
                        Integer.toString(bytes.length), "accept-ranges", "bytes", "etag", Capture.tag(bytes))),
                response.headers());
        assertEquals(content, response.body());
        assertEquals(List.of("/one/" + file), this.upstream.paths());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/maven/com/example/a/maven-metadata.xml",
            "/maven/com/example/maven/metadata/maven-metadata.xml",
            "/maven/com/example/a/1.0-SNAPSHOT/a-1.0-SNAPSHOT.jar", "/maven/com/example/a/1.0/", "/maven/", "/",
            "/unknown/com/example/a/1.0/a-1.0.jar", "/npm/com/example/a/1.0/a-1.0.jar" })
    void servesNothingElseAndAsksNoUpstream(final String path) throws IOException {
        this.assertRefused("HTTP/1.1 404 Not Found", path);
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void keepsToOneMirrorForMissingArtifact() throws IOException {
        final var file = artifact();
        this.assertRefused("HTTP/1.1 404 Not Found", "/maven/" + file);
        assertEquals(List.of("/one/" + file), this.upstream.paths());
    }

    /** Everything below a denied version, and a denied file, in each spelling that is accepted. */
    @ParameterizedTest
    @ValueSource(strings = { "/maven/com/example/denied/1.0/denied-1.0.jar",
            "/maven/com/example/denied/1.0/denied-1.0-sources.jar", "/maven/com/example/denied/1.0/denied-1.0.pom.sha1",
            "/maven/com/example/denied/1.0/denied-1.0.jar.asc", "/maven/com/example/denied/1.0/denied-1.0.jar?a=b",
            "/maven/com/example/%64enied/1%2E0/denied-1%2e0.jar", "/m%61ven/com/example/denied/1.0/denied-1.0.jar",
            "/maven/com/example/one-file/1.0/one-file-1.0.jar", "/maven/com/example/one-file/1.0/one-file-1.0%2Ejar",
            "/maven/com/example/denied/2.0-SNAPSHOT/denied-2.0-20261226.101500-3.jar",
            "/maven/com/example/denied/2%2E0-%53NAPSHOT/denied-2.0-20261226%2E101500-3.jar" })
    void refusesDeniedPathAndAsksNoUpstream(final String path) throws IOException {
        this.assertRefused("HTTP/1.1 403 Forbidden", path);
        final var client = this.connect();
        client.request("HEAD", path);
        assertEquals("HTTP/1.1 403 Forbidden", client.head().status());
        assertEquals(List.of(), this.upstream.paths());
    }

    @ParameterizedTest
    @ValueSource(strings = { "com/example/denied/1.0.1/denied-1.0.1.jar", "com/example/one-file/1.0/one-file-1.0.pom" })
    void servesWhatIsBesideDeniedPath(final String file) throws IOException {
        this.upstream.publishArtifact("one", file, CONTENT);
        final var client = this.connect();
        client.request("GET", "/maven/" + file);
        client.response().assertComplete(CONTENT);
    }

    @Test
    void asksTheSecondMirrorIfTheFirstIsUnavailable() throws IOException {
        final var file = this.upstream.publishArtifact("two", CONTENT);
        this.upstream.refuse("/one/" + file, 503);
        final var client = this.connect();
        client.request("GET", "/maven/" + file);
        client.response().assertComplete(CONTENT);
        assertEquals(List.of("/one/" + file, "/two/" + file, "/two/" + file + ".sha512", "/two/" + file + ".sha256",
                "/two/" + file + ".sha1"), this.upstream.paths());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void refusesWrongAndMissingChecksum(final boolean wrong) throws IOException {
        final var file = artifact();
        this.upstream.publish("/one/" + file, CONTENT);
        if (wrong) {
            this.upstream.publish("/one/" + file + ".sha1", sha1(randomBytes(1)).getBytes(StandardCharsets.US_ASCII));
        }
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/maven/" + file);
        // The line can follow the response; the timeout of the class ends a wait for one that never comes.
        while (this.log.entries().stream().noneMatch(entry -> entry.contains("Security event"))) {
            LockSupport.parkNanos(1000);
        }
    }

    @Test
    void servesUpToTheLargestSizeOnly() throws IOException {
        final var largest = randomBytes(LARGEST);
        final var file = this.upstream.publishArtifact("one", largest);
        final var client = this.connect();
        client.request("GET", "/maven/" + file);
        client.response().assertComplete(largest);
        final var larger = this.upstream.publishArtifact("one", randomBytes(LARGEST + 1));
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/maven/" + larger);
    }

    /**
     * A client, by the address that the proxy names, has eight downloads at once. An entry that is no address does not
     * name a client of its own.
     */
    @ParameterizedTest
    @CsvSource({ "203.0.113.1, 203.0.113.2", "not-an-address-%d, 203.0.113.2", "2001:db8::1, 2001:db8::2" })
    void countsDownloadsByTheForwardedAddress(final String forwarded, final String another) throws Exception {
        this.assertEightPlaces("maven", "one", i -> new String[] { "X-Forwarded-For: " + forwarded.formatted(i) },
                "X-Forwarded-For: " + another);
    }

    /** Eight downloads of one token from two addresses fill its places, another token from one of them has its own. */
    @Test
    void countsDownloadsByTheToken() throws Exception {
        final var login = AccessTest.basic(this.upstream.valid);
        this.assertEightPlaces("restricted", "restricted",
                i -> new String[] { login, "X-Forwarded-For: 203.0.113." + (1 + i % 2) },
                AccessTest.basic(this.upstream.second), "X-Forwarded-For: 203.0.113.1");
    }

    /**
     * Checks that eight downloads with these header fields are all that one client gets at once, and that a request
     * with the {@code another} fields is another client's.
     */
    private void assertEightPlaces(final String repository, final String mirror, final IntFunction<String[]> fields,
            final String... another) throws Exception {
        final var release = new CountDownLatch(1);
        final BlockingQueue<String> arrived = new LinkedBlockingQueue<>();
        final var downloads = new ArrayList<WireClient>();
        final var below = "/" + repository + "/";
        try {
            for (var i = 0; i < FILLS_PER_CLIENT; i++) {
                downloads.add(this.download(below + this.held(mirror, release, arrived), fields.apply(i)));
            }
            for (var i = 0; i < FILLS_PER_CLIENT; i++) {
                assertNotNull(arrived.poll(5, TimeUnit.SECONDS), "a download did not start");
            }
            final var ninth = this.held(mirror, release, arrived);
            downloads.add(this.download(below + ninth, fields.apply(FILLS_PER_CLIENT)));
            // Long enough for a request that may go on to reach the upstream, far shorter than the admission wait.
            assertNull(arrived.poll(1, TimeUnit.SECONDS), "a ninth download of one client started");
            final var other = this.held(mirror, release, arrived);
            downloads.add(this.download(below + other, another));
            assertEquals(other, arrived.poll(5, TimeUnit.SECONDS));
            release.countDown();
            for (final var client : downloads) {
                final var response = client.response();
                // Content that was verified by then says private.
                ("restricted".equals(repository) ? AccessTest.restricted(response) : response).assertComplete(CONTENT);
            }
            assertEquals(ninth, arrived.poll());
        } finally {
            release.countDown();
        }
    }

    /** An artifact whose body the upstream holds back until the latch opens, after telling that it was asked. */
    private String held(final String mirror, final CountDownLatch release, final BlockingQueue<String> arrived) {
        final var file = this.upstream.publishArtifact(mirror, CONTENT);
        this.upstream.answer("/" + mirror + "/" + file, exchange -> {
            exchange.sendResponseHeaders(200, CONTENT.length);
            exchange.getResponseBody().flush();
            arrived.add(file);
            try {
                release.await();
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
            exchange.getResponseBody().write(CONTENT);
            exchange.close();
        });
        return file;
    }

    private WireClient download(final String path, final String... fields) throws IOException {
        final var client = this.connect();
        client.request("GET", path, fields);
        return client;
    }

    private void assertRefused(final String status, final String path) throws IOException {
        final var client = this.connect();
        client.request("GET", path);
        final var response = client.response();
        assertEquals(status, response.status());
        assertEquals(REFUSED, response.headers());
    }

    static void assertHeadOf(final byte[] content, final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(Capture.ofContent(Map.of("content-length", Integer.toString(content.length), "accept-ranges",
                "bytes", "etag", Capture.tag(content))), response.headers());
        assertArrayEquals(new byte[0], response.body().getBytes(StandardCharsets.US_ASCII));
    }

    private WireClient connect() throws IOException {
        final var client = new WireClient(this.url.getPort());
        this.clients.add(client);
        return client;
    }

    private static byte[] randomBytes(final int length) {
        final var bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        return bytes;
    }
}
