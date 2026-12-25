package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.RepositoryUpstream.artifact;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import jakarta.inject.Inject;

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

/** Who may read a repository, on the wire: {@code restricted} needs a token, {@code releases} does not. */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AccessTest {

    private static final byte[] CONTENT = "nucleus ".repeat(128).getBytes(StandardCharsets.US_ASCII);
    private static final String RANGE = "Range: bytes=10-19";
    private static final String UNCHANGED = "If-None-Match: " + Capture.tag(CONTENT);
    /** So that the log line names an address that does not depend on the machine. */
    private static final String FORWARDED = "X-Forwarded-For: 203.0.113.7";

    @SuppressWarnings("NullAway.Init") // Set by the test resource, see RepositoryUpstream.inject.
    RepositoryUpstream upstream;

    @Inject
    AgroalDataSource dataSource;

    @TestHTTPResource("/")
    URL url;

    private LogCapture log;

    @BeforeEach
    void open() throws SQLException {
        IndexTables.empty(this.dataSource);
        this.upstream.reset();
        this.log = new LogCapture();
    }

    @AfterEach
    void close() throws SQLException {
        this.log.close();
        IndexTables.empty(this.dataSource);
    }

    @Test
    void servesWithToken() throws IOException {
        final var path = "/restricted/" + this.upstream.publishArtifact("restricted", CONTENT);
        final var login = basic(this.upstream.valid);
        try (var client = this.connect()) {
            client.request("GET", path, login);
            restricted(client.response()).assertComplete(CONTENT);
            client.request("GET", path, login);
            restricted(client.response()).assertVerified(CONTENT);
            client.request("HEAD", path, login);
            RepositoryEndpointTest.assertHeadOf(CONTENT, restricted(client.head()));
            client.request("GET", path, login, RANGE);
            restricted(client.response()).assertPart(CONTENT, 10, 20);
            client.request("GET", path, login, UNCHANGED);
            final var unchanged = restricted(client.head());
            assertEquals("HTTP/1.1 304 Not Modified", unchanged.status());
            assertEquals(Capture.ofContent(Map.of("etag", Capture.tag(CONTENT))), unchanged.headers());
        }
        assertEquals(List.of(), this.log.entries());
    }

    /** Whether the file is cached, exists, is missing, denied or none that nucleus serves makes no difference. */
    @ParameterizedTest
    @CsvSource({ "none, 401 Unauthorized,", "wrong, 401 Unauthorized, unknown password",
            "twice, 401 Unauthorized, the Authorization header is not one Basic login",
            "expired, 401 Unauthorized, token expired has expired",
            "unlisted, 403 Forbidden, token unlisted is not listed in access" })
    void refusesBeforeLookingAtTheFile(final String token, final String status, final String reason)
            throws IOException, SQLException {
        final var cached = this.upstream.publishArtifact("restricted", CONTENT);
        try (var client = this.connect()) {
            client.request("GET", "/restricted/" + cached, basic(this.upstream.valid));
            restricted(client.response()).assertComplete(CONTENT);
        }
        final var files = List.of(cached, this.upstream.publishArtifact("restricted", CONTENT), artifact(),
                "com/example/denied/1.0/denied-1.0.jar", "com/example/a/maven-metadata.xml", "");
        this.upstream.forgetRequests();
        final var entries = this.entries();
        final var fields = Stream.concat(Stream.of(FORWARDED), this.login(token).stream()).toList();
        final var headers = refusal(status);
        // As for every empty answer, a HEAD gets no length.
        final var headOnly = new HashMap<>(headers);
        headOnly.remove("content-length");
        var requests = 0;
        try (var client = this.connect()) {
            for (final var file : files) {
                for (final var request : List.of("GET", "HEAD", "GET " + RANGE, "GET " + UNCHANGED)) {
                    final var parts = request.split(" ", 2);
                    client.request(parts[0], "/restricted/" + file,
                            Stream.concat(fields.stream(), Stream.of(parts).skip(1)).toArray(String[]::new));
                    final var head = "HEAD".equals(parts[0]);
                    final var response = head ? client.head() : client.response();
                    assertEquals("HTTP/1.1 " + status, response.status());
                    assertEquals(head ? headOnly : headers, response.headers());
                    assertEquals("", response.body());
                    requests++;
                }
            }
        }
        assertEquals(
                reason == null ? List.of()
                        : Collections.nCopies(requests,
                                "WARN Refused a request for restricted from 203.0.113.7: " + reason),
                this.log.entries());
        assertEquals(List.of(), this.upstream.paths());
        assertEquals(entries, this.entries());
    }

    @ParameterizedTest
    @ValueSource(strings = { "Accept: */*", "Authorization: Basic made-up", "Authorization: Bearer made-up" })
    void readsAnonymousRepositoryWhateverIsSent(final String field) throws IOException {
        final var path = "/maven/" + this.upstream.publishArtifact("one", CONTENT);
        try (var client = this.connect()) {
            client.request("GET", path, field);
            client.response().assertComplete(CONTENT);
        }
        assertEquals(List.of(), this.log.entries());
    }

    /** The tag of content is its digest. Knowing it finds nothing in a repository whose upstream lacks the file. */
    @Test
    void findsNothingByKnownDigest() throws IOException {
        final var file = this.upstream.publishArtifact("restricted", CONTENT);
        try (var client = this.connect()) {
            client.request("GET", "/restricted/" + file, basic(this.upstream.valid));
            restricted(client.response()).assertComplete(CONTENT);
            this.upstream.forgetRequests();
            client.request("GET", "/maven/" + file, UNCHANGED);
            final var response = client.response();
            assertEquals("HTTP/1.1 404 Not Found", response.status());
            assertEquals(RepositoryEndpointTest.REFUSED, response.headers());
        }
        assertEquals(List.of("/one/" + file), this.upstream.paths());
    }

    @Test
    void keepsTheClientsAuthorizationFromTheUpstream() throws IOException {
        final var file = this.upstream.publishArtifact("restricted", CONTENT);
        final var login = basic(this.upstream.valid);
        try (var client = this.connect()) {
            client.request("GET", "/restricted/" + file, login);
            restricted(client.response()).assertComplete(CONTENT);
            client.request("GET", "/restricted/" + file + ".sha1", login);
            restricted(client.response())
                    .assertComplete(RepositoryUpstream.sha1(CONTENT).getBytes(StandardCharsets.US_ASCII));
        }
        final var path = "/restricted/" + file;
        assertEquals(List.of(path, path + ".sha512", path + ".sha256", path + ".sha1", path + ".sha1"),
                this.upstream.paths());
        for (final var seen : this.upstream.requests()) {
            assertFalse(seen.headers().containsKey("Authorization"), seen.path());
        }
    }

    /**
     * The response without its {@code Cache-Control: private}. It must have that, or {@code no-store}, which stays:
     * only content that still arrives may have it.
     */
    static Capture restricted(final Capture response) {
        final var caching = String.valueOf(response.headers().get("cache-control"));
        assertTrue(Set.of("private", "no-store").contains(caching), caching);
        return new Capture(response.raw().replaceFirst("(?i)cache-control: private\r\n", ""));
    }

    /** The header field or fields with which a request of this kind logs in, if it does. */
    private Optional<String> login(final String kind) {
        return Optional.ofNullable(switch (kind) {
            case "wrong" -> basic(RepositoryUpstream.token());
            case "twice" -> basic(this.upstream.valid) + "\r\n" + basic(this.upstream.valid);
            case "expired" -> basic(this.upstream.expired);
            case "unlisted" -> basic(this.upstream.unlisted);
            default -> null;
        });
    }

    private static Map<String, String> refusal(final String status) {
        final var headers = new HashMap<>(RepositoryEndpointTest.REFUSED);
        if (status.startsWith("401")) {
            headers.put("www-authenticate", "Basic realm=\"nucleus\"");
        }
        return headers;
    }

    private long entries() throws SQLException {
        try (var connection = this.dataSource.getConnection();
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT count(*) FROM cache_entry")) {
            return result.next() ? result.getLong(1) : -1;
        }
    }

    private WireClient connect() throws IOException {
        return new WireClient(this.url.getPort());
    }

    static String basic(final String password) {
        return "Authorization: Basic "
                + Base64.getEncoder().encodeToString(("ci:" + password).getBytes(StandardCharsets.US_ASCII));
    }
}
