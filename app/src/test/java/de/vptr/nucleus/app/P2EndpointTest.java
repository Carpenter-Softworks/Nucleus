package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.P2Documents.artifacts;
import static de.vptr.nucleus.app.P2Documents.bundle;
import static de.vptr.nucleus.app.P2Documents.listed;
import static de.vptr.nucleus.app.P2Documents.publishBundle;
import static de.vptr.nucleus.app.P2Documents.publishDocument;
import static de.vptr.nucleus.app.P2Documents.unpacked;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import jakarta.inject.Inject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.fill.Capture;
import de.vptr.nucleus.core.config.Limits;
import de.vptr.nucleus.core.parse.ParsePlaces;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/**
 * p2 repositories from the request to the upstream and back. First uses stay in the shared database, so each test has
 * artifacts of its own; those that the configuration denies are always published alike.
 */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class P2EndpointTest extends RepositoryTests {

    private static final byte[] CONTENT = randomBytes(1024);
    private static final String DOCUMENT = "/p2/artifacts.jar";

    @Inject
    ParsePlaces places;

    /** What another class that asks for the places gets. */
    @Inject
    ParsePlaces placesOfOthers;

    private static String plugin() {
        return "plugins/" + bundle() + "_1.0.0.jar";
    }

    /** Takes a place on a thread of its own and holds it until the release. */
    private Thread holding(final CountDownLatch held, final CountDownLatch release) {
        return Thread.ofVirtual().start(new FutureTask<>(() -> this.places.run(() -> {
            held.countDown();
            try {
                // Timed, so that a holder never looks like the one that waits for a place.
                return release.await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
        })));
    }

    /** Otherwise p2, apt and PyPI would each have as many places as the file says. */
    @Test
    void sharesPlacesToParseAmongAllFormats() {
        assertSame(this.places, this.placesOfOthers);
    }

    /** The file names one more than the default, so that a bean that ignores the key has too few places. */
    @Test
    void parsesAsManyAtOnceAsTheFileSays() throws InterruptedException {
        final var count = Limits.DEFAULTS.lookUps() + 1;
        final var held = new CountDownLatch(count);
        final var release = new CountDownLatch(1);
        final var readings = new ArrayList<Thread>();
        try {
            for (var i = 0; i < count; i++) {
                readings.add(this.holding(held, release));
            }
            assertTrue(held.await(5, TimeUnit.SECONDS));
            final var more = new CountDownLatch(1);
            final var waiter = this.holding(more, release);
            readings.add(waiter);
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (waiter.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }

            assertEquals(Thread.State.WAITING, waiter.getState());
            assertEquals(1, more.getCount());
        } finally {
            release.countDown();
            for (final var reading : readings) {
                assertTrue(reading.join(Duration.ofSeconds(5)));
            }
        }
    }

    @Test
    void fetchesDocumentAndArtifactOnce() throws IOException {
        final var file = plugin();
        publishBundle(this.upstream, "p2/", file, CONTENT);
        final var client = this.connect();
        client.request("GET", "/p2/" + file);
        client.response().assertComplete(CONTENT);
        assertEquals(List.of(DOCUMENT, "/p2/" + file), this.upstream.paths());
        this.upstream.forgetRequests();

        client.request("GET", "/p2/" + file);
        client.response().assertVerified(CONTENT);
        client.request("HEAD", "/p2/" + file);
        assertHeadOf(CONTENT, client.head());
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void servesStoredArtifactWithoutItsDocumentAndUpstream() throws IOException, SQLException {
        final var file = plugin();
        publishBundle(this.upstream, "p2/", file, CONTENT);
        final var client = this.connect();
        client.request("GET", "/p2/" + file);
        client.response().assertComplete(CONTENT);
        try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate("DELETE FROM cache_entry WHERE path = 'artifacts.jar'"));
        }
        this.upstream.reset();
        this.upstream.refuse(DOCUMENT, 503);
        this.upstream.refuse("/p2/" + file, 503);

        client.request("GET", "/p2/" + file);
        client.response().assertVerified(CONTENT);
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void asksForNoArtifactThatTheDocumentDoesNotList() throws IOException {
        final var file = plugin();
        this.upstream.publish("/p2/" + file, CONTENT);
        publishDocument(this.upstream, "p2/", "artifacts", true, artifacts(listed(plugin(), CONTENT)));

        this.assertRefused("HTTP/1.1 404 Not Found", "/p2/" + file);
        assertEquals(List.of(DOCUMENT), this.upstream.paths());
    }

    @Test
    void asksForNoArtifactWhereThereIsNoDocument() throws IOException {
        final var file = plugin();
        this.upstream.publish("/p2/none/" + file, CONTENT);

        this.assertRefused("HTTP/1.1 404 Not Found", "/p2/none/" + file);
        assertEquals(List.of("/p2/none/artifacts.jar", "/p2/none/artifacts.xml"), this.upstream.paths());
    }

    @Test
    void refusesWrongArtifact() throws IOException {
        final var file = plugin();
        publishBundle(this.upstream, "p2/", file, CONTENT);
        final var wrong = CONTENT.clone();
        wrong[0]++;
        this.upstream.publish("/p2/" + file, wrong);

        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/p2/" + file);
        this.awaitLine("WARN Security event");
    }

    /** The upstream holds back the last byte until the client has the head, so that the response has begun. */
    @Test
    void breaksOffLargeWrongArtifact() throws IOException {
        final var file = plugin();
        final var content = randomBytes(200 * 1024);
        publishDocument(this.upstream, "p2/", "artifacts", true, artifacts(listed(file, CONTENT)));
        final var release = this.upstream.publishHeldBack("/p2/" + file, content);
        final var client = this.connect();
        try {
            client.request("GET", "/p2/" + file);
            final var head = client.head();
            assertEquals("HTTP/1.1 200 OK", head.status());
            assertEquals(Integer.toString(content.length), head.headers().get("content-length"));
        } finally {
            release.countDown();
        }
        final var received = client.untilClosed().body().length();
        assertTrue(received <= content.length - 64 * 1024, () -> received + " bytes of " + content.length);
        this.awaitLine("WARN Security event");
    }

    @Test
    void refusesArtifactWithoutChecksum() throws IOException {
        final var file = plugin();
        this.upstream.publish("/p2/" + file, CONTENT);
        publishDocument(this.upstream, "p2/", "artifacts", true, artifacts(listed(file)));

        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/p2/" + file);
    }

    @Test
    void servesTheSameArtifactOfEachDirectory() throws IOException {
        final var file = plugin();
        final var other = randomBytes(512);
        publishBundle(this.upstream, "p2/a/", file, CONTENT);
        publishBundle(this.upstream, "p2/b/c/", file, other);
        final var client = this.connect();
        client.request("GET", "/p2/a/" + file);
        client.response().assertComplete(CONTENT);
        client.request("GET", "/p2/b/c/" + file);
        client.response().assertComplete(other);
        assertEquals(List.of("/p2/a/artifacts.jar", "/p2/a/" + file, "/p2/b/c/artifacts.jar", "/p2/b/c/" + file),
                this.upstream.paths());
    }

    @ParameterizedTest
    @ValueSource(strings = { "plugins/%s_1.0.0.jar", "features/%s_1.0.0.jar", "binary/%s_1.0.0" })
    void servesEachKindOfArtifact(final String kind) throws IOException {
        final var file = kind.formatted(bundle());
        publishBundle(this.upstream, "p2/", file, CONTENT);
        final var client = this.connect();
        client.request("GET", "/p2/" + file);
        client.response().assertComplete(CONTENT);
    }

    @Test
    void answersRangeAndCondition() throws IOException {
        final var file = plugin();
        publishBundle(this.upstream, "p2/", file, CONTENT);
        final var client = this.connect();
        client.request("GET", "/p2/" + file);
        client.response().assertComplete(CONTENT);

        client.request("GET", "/p2/" + file, "Range: bytes=10-19");
        client.response().assertPart(CONTENT, 10, 20);
        client.request("GET", "/p2/" + file, "If-None-Match: " + Capture.tag(CONTENT));
        final var unchanged = client.head();
        assertEquals("HTTP/1.1 304 Not Modified", unchanged.status());
        assertEquals(Capture.ofContent(Map.of("etag", Capture.tag(CONTENT))), unchanged.headers());
    }

    @Test
    void passesTheIndexOnAsItIs() throws IOException {
        final var index = "version=1\nmetadata.repository.factory.order=content.xml,!\n".getBytes(US_ASCII);
        this.upstream.publish("/p2/nested/p2.index", index, "text/plain");
        final var client = this.connect();
        for (var i = 0; i < 2; i++) {
            client.request("GET", "/p2/nested/p2.index");
            final var response = client.response();
            assertEquals("HTTP/1.1 200 OK", response.status());
            assertEquals(
                    Capture.ofContent(Map.of("content-type", "text/plain", "content-length",
                            Integer.toString(index.length), "accept-ranges", "bytes", "etag", Capture.tag(index))),
                    response.headers());
            assertArrayEquals(index, response.body().getBytes(ISO_8859_1));
        }
        assertEquals(List.of("/p2/nested/p2.index"), this.upstream.paths());
    }

    /**
     * By a relative location and by the upstream's URL; one that no upstream covers leads nowhere. A reference that is
     * left out is logged.
     */
    @Test
    void leadsTheChildrenOfCompositeToNucleus() throws IOException {
        final var host = bundle() + ".example";
        final var absolute = this.upstream.mirror("p2") + "two";
        publishDocument(this.upstream, "p2/composite/", "compositeContent", true,
                "<repository><references><repository uri='https://%s/p2'/></references><children>".formatted(host)
                        + "<child location='one'/><child location='%s'/><child location='https://%s/p2'/>"
                                .formatted(absolute, host)
                        + "</children></repository>");
        final var client = this.connect();
        client.request("GET", "/p2/composite/compositeContent.jar");
        final var response = client.response();
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals("application/java-archive", response.headers().get("content-type"));
        final var document = unpacked(response.body());
        assertTrue(document.contains("location=\"https://npm.example.org/p2/composite/one/\""), document);
        assertTrue(document.contains("location=\"https://npm.example.org/p2/two/\""), document);
        assertTrue(document.contains("location=\"https://npm.example.org/p2/-/outside/" + host + "/\""), document);
        final var line = this.awaitLine("WARN Left out of a document: ");
        assertTrue(line.startsWith("WARN Left out of a document: a reference to " + host + "; for ResourceKey["), line);
    }

    @Test
    void takesPlainDocumentOfUpstream() throws IOException {
        publishDocument(this.upstream, "p2/plain/", "content", false, "<repository name='plain'/>");
        final var client = this.connect();
        client.request("GET", "/p2/plain/content.jar");
        final var document = unpacked(client.response().body());
        assertTrue(document.contains("name=\"plain\""), document);
        assertEquals(List.of("/p2/plain/content.jar", "/p2/plain/content.xml"), this.upstream.paths());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/p2/", "/p2/content.xml", "/p2/content.xml.xz", "/p2/site.xml",
            "/p2/-/outside/elsewhere.example/", "/p2/-/content.jar", "/p2/content.jar/", "/p2/p2.index/",
            "/p2/plugins/a_1.0.0.jar/" })
    void servesNothingElseAndAsksNoUpstream(final String path) throws IOException {
        this.assertRefused("HTTP/1.1 404 Not Found", path);
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void acceptsNoPost() throws IOException {
        final var client = this.connect();
        client.request("POST", "/p2/content.jar");
        assertEquals("HTTP/1.1 405 Method Not Allowed", client.head().status());
        assertEquals(List.of(), this.upstream.paths());
    }

    /** A denied version of a plugin, in each spelling that is accepted and in two more directories. */
    @ParameterizedTest
    @ValueSource(strings = { "/p2/plugins/org.example.denied_1.0.0.jar", "/p2/plugins/org.example.denied%5F1.0.0.jar",
            "/p2/plugins/org%2Eexample%2Edenied_1%2E0%2E0%2Ejar", "/p%32/plugins/org.example.denied_1.0.0.jar",
            "/p2/plugins/org.example.denied_1.0.0.jar?a=b", "/p2/second/plugins/org.example.denied_1.0.0.jar",
            "/p2/@second%2fplugins/org.example.denied_1.0.0.jar" })
    void refusesDeniedArtifactAndAsksNoUpstream(final String path) throws IOException {
        publishBundle(this.upstream, "p2/", "plugins/org.example.denied_1.0.0.jar", CONTENT);
        publishBundle(this.upstream, "p2/second/", "plugins/org.example.denied_1.0.0.jar", CONTENT);
        publishBundle(this.upstream, "p2/@second/", "plugins/org.example.denied_1.0.0.jar", CONTENT);

        this.assertDenied(path);
    }

    /** No request can store an artifact below the directory, so the stored one is moved there in the index. */
    @Test
    void refusesWhatIsNotStoredBelowDeniedDirectory() throws IOException, SQLException {
        final var id = bundle();
        final var stored = "plugins/" + id + "_1.0.0.jar";
        final var missing = plugin();
        publishBundle(this.upstream, "p2/denied-directory/", missing, CONTENT);
        publishDocument(this.upstream, "p2/denied-directory/", "content", true, "<repository/>");
        this.upstream.publish("/p2/denied-directory/p2.index", "version=1\n".getBytes(US_ASCII));

        this.assertDenied("/p2/denied-directory/content.jar");
        this.assertDenied("/p2/denied-directory/p2.index");
        this.assertDenied("/p2/denied-directory/" + missing);

        publishBundle(this.upstream, "p2/", stored, CONTENT);
        final var client = this.connect();
        client.request("GET", "/p2/" + stored);
        client.response().assertComplete(CONTENT);
        try (var connection = this.dataSource.getConnection();
                var statement = connection.prepareStatement("UPDATE cache_entry SET path = ? WHERE path = ?")) {
            statement.setString(1, "plugins/" + id + "/1.0.0/-/denied-directory");
            statement.setString(2, "plugins/" + id + "/1.0.0");
            assertEquals(1, statement.executeUpdate());
        }
        this.upstream.forgetRequests();

        client.request("GET", "/p2/denied-directory/" + stored);
        client.response().assertVerified(CONTENT);
        assertEquals(List.of(), this.upstream.paths());
    }

    /** The connection stays usable for the GET that follows. */
    @Test
    void answersHeadOfArtifactThatIsNotStored() throws IOException {
        final var file = plugin();
        publishBundle(this.upstream, "p2/", file, CONTENT);
        final var client = this.connect();
        client.request("HEAD", "/p2/" + file);
        assertHeadOf(CONTENT, client.head());
        client.request("GET", "/p2/" + file);
        client.response().assertComplete(CONTENT);
        assertEquals(List.of(DOCUMENT, "/p2/" + file), this.upstream.paths());
    }

    /** Also for what is stored by then. */
    @Test
    void asksForTokenBeforeAnythingIsLookedUp() throws IOException {
        final var file = plugin();
        publishBundle(this.upstream, "p2-restricted/", file, CONTENT);
        this.assertUnauthorized("/p2-restricted/" + file);
        assertEquals(List.of(), this.upstream.paths());

        final var client = this.connect();
        client.request("GET", "/p2-restricted/" + file, AccessTest.basic(this.upstream.valid));
        AccessTest.restricted(client.response()).assertComplete(CONTENT);
        this.upstream.forgetRequests();
        this.assertUnauthorized("/p2-restricted/" + file);
        this.assertUnauthorized("/p2-restricted/p2.index");
        this.assertUnauthorized("/p2-restricted/content.jar");
        assertEquals(List.of(), this.upstream.paths());
    }

    private void assertUnauthorized(final String path) throws IOException {
        final var client = this.connect();
        client.request("GET", path);
        assertEquals("HTTP/1.1 401 Unauthorized", client.response().status());
    }
}
