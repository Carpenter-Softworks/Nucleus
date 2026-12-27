package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.RepositoryUpstream.ABBREVIATED;
import static de.vptr.nucleus.app.RepositoryUpstream.FULL;
import static de.vptr.nucleus.app.RepositoryUpstream.NPM;
import static de.vptr.nucleus.app.RepositoryUpstream.document;
import static de.vptr.nucleus.app.RepositoryUpstream.link;
import static de.vptr.nucleus.app.RepositoryUpstream.packageName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.fill.Capture;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/**
 * npm packages from the request to the upstream and back. First uses stay in the shared database, so each test has
 * packages of its own; those that the configuration denies or names beside a denied one are always published alike.
 */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NpmEndpointTest extends RepositoryTests {

    private static final byte[] CONTENT = randomBytes(1024);
    /** What npm sends where it wants the abbreviated document, as for {@code npm outdated}. */
    private static final String INSTALL = "Accept: " + ABBREVIATED + "; q=1.0, application/json; q=0.8, */*";

    @Test
    void fetchesEachRepresentationOnce() throws IOException, SQLException {
        final var name = packageName();
        this.upstream.publishPackage(name, "1.0.0");
        final var full = document(name, FULL, NPM, "1.0.0");
        final var abbreviated = document(name, ABBREVIATED, NPM, "1.0.0");
        final var client = this.connect();
        for (final var accept : List.of("Accept: */*", "", "Accept: " + FULL)) {
            client.request("GET", "/npm/" + name, fields(accept));
            assertDocument(full, FULL, client.response());
        }
        // The values of several header fields count.
        for (final var accept : List.of(INSTALL, "Accept: " + FULL + "\r\nAccept: " + ABBREVIATED)) {
            client.request("GET", "/npm/" + name, accept);
            assertDocument(abbreviated, ABBREVIATED, client.response());
        }
        assertEquals(List.of("/npm/" + name, "/npm/" + name), this.upstream.paths());
        assertEquals(List.of(FULL, ABBREVIATED + "; q=1.0, application/json; q=0.8, */*"),
                this.upstream.requests().stream().map(seen -> seen.headers().getFirst("Accept")).toList());
        assertEquals(List.of(name + "/-/abbreviated", name + "/-/full"), this.cached());
    }

    @ParameterizedTest
    @ValueSource(strings = { FULL, ABBREVIATED })
    void variesByAccept(final String type) throws IOException {
        final var name = packageName();
        this.upstream.publishPackage(name, "1.0.0");
        final var content = document(name, type, NPM, "1.0.0");
        final var path = "/npm/" + name;
        final var accept = "Accept: " + type;
        final var client = this.connect();
        client.request("HEAD", path, accept);
        assertEquals(headers(content, type), client.head().headers());
        client.request("GET", path, accept);
        assertDocument(content, type, client.response());

        client.request("GET", path, accept, "Range: bytes=10-19");
        final var part = client.response();
        assertEquals("HTTP/1.1 206 Partial Content", part.status());
        final var expected = new HashMap<>(headers(content, type));
        expected.put("content-length", "10");
        expected.put("content-range", "bytes 10-19/" + content.length);
        assertEquals(expected, part.headers());
        assertEquals(new String(content, StandardCharsets.US_ASCII).substring(10, 20), part.body());

        client.request("GET", path, accept, "If-None-Match: " + Capture.tag(content));
        final var unchanged = client.head();
        assertEquals("HTTP/1.1 304 Not Modified", unchanged.status());
        expected.remove("content-length");
        expected.remove("content-range");
        expected.remove("accept-ranges");
        assertEquals(expected, unchanged.headers());
        assertEquals(List.of(path), this.upstream.paths());
    }

    @Test
    void servesTarball() throws IOException {
        final var name = packageName();
        this.upstream.publishTarball(name, "1.0.0", CONTENT);
        final var path = "/npm/" + name + "/-/" + name + "-1.0.0.tgz";
        final var client = this.connect();
        client.request("HEAD", path);
        assertHeadOf(CONTENT, client.head());
        client.request("GET", path);
        client.response().assertComplete(CONTENT);
        client.request("GET", path);
        client.response().assertVerified(CONTENT);
        client.request("HEAD", path);
        assertHeadOf(CONTENT, client.head());
        // All of it from the one fill that the HEAD began.
        final var download = URI.create(link(this.upstream.npmMirror(), name, "1.0.0")).getRawPath();
        assertEquals(List.of("/npm/" + name + "/1.0.0", download), this.upstream.paths());
    }

    @Test
    void refusesWrongTarball() throws IOException {
        final var name = packageName();
        this.upstream.publishTarball(name, "1.0.0", CONTENT);
        final var wrong = CONTENT.clone();
        wrong[0]++;
        this.upstream.publish(URI.create(link(this.upstream.npmMirror(), name, "1.0.0")).getRawPath(), wrong);
        this.assertRefused("HTTP/1.1 502 Bad Gateway", link("/npm/", name, "1.0.0"));
        this.awaitLine("WARN Security event");
    }

    @Test
    void takesEverySpellingOfScopedName() throws IOException {
        final var scope = packageName();
        final var name = "@" + scope + "/name";
        this.upstream.publishPackage(name, "1.0.0");
        this.upstream.publishTarball(name, "1.0.0", CONTENT);
        final var client = this.connect();
        for (final var spelling : Stream.of("@%s/name", "@%s%%2fname", "@%s%%2Fname", "%%40%s%%2fname", "%%40%s/name")
                .map(spelling -> "/npm/" + spelling.formatted(scope)).toList()) {
            client.request("GET", spelling);
            assertDocument(document(name, FULL, NPM, "1.0.0"), FULL, client.response());
            client.request("GET", spelling + "/-/name-1.0.0.tgz");
            final var tarball = client.response();
            assertEquals("HTTP/1.1 200 OK", tarball.status());
            assertEquals(new String(CONTENT, StandardCharsets.ISO_8859_1), tarball.body());
        }
        final var escaped = "/npm/@" + scope + "%2fname";
        assertEquals(List.of(escaped, escaped + "/1.0.0", "/npm/" + name + "/-/name-1.0.0.tgz"), this.upstream.paths());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/npm/", "/npm/name/", "/npm/name/1.0.0", "/npm/name/latest", "/npm/-/ping",
            "/npm/-/npm/v1/keys", "/npm/name/-/other-1.0.0.tgz", "/npm/express/-/express-3.0.0rc3.tgz", "/npm/a~b" })
    void asksNoUpstreamOutsideTheGrammar(final String path) throws IOException {
        this.assertRefused("HTTP/1.1 404 Not Found", path);
        assertEquals(List.of(), this.upstream.paths());
    }

    /** A denied scope, package and version, in each spelling that is accepted. */
    @ParameterizedTest
    @ValueSource(strings = { "/npm/@denied/x", "/npm/@denied%2fx", "/npm/@denied%2Fx", "/npm/%40denied%2fx",
            "/npm/%40denied/x", "/npm/@denied/x/-/x-1.0.0.tgz", "/npm/@denied%2fx/-/x-1.0.0.tgz", "/npm/denied-package",
            "/npm/denied-package/-/denied-package-1.0.0.tgz", "/npm/denied%2Dpackage",
            "/npm/one-version/-/one-version-1.0.0.tgz", "/npm/one-version/-/one-version-1%2E0%2E0.tgz" })
    void refusesDeniedPathAndAsksNoUpstream(final String path) throws IOException {
        this.assertDenied(path);
    }

    /** The rule for a package covers the representation that is stored under a path of its own. */
    @Test
    void refusesTheAbbreviatedDocumentOfDeniedPackage() throws IOException {
        final var client = this.connect();
        client.request("GET", "/npm/denied-package", INSTALL);

        assertEquals("HTTP/1.1 403 Forbidden", client.response().status());
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void servesWhatIsBesideDeniedVersion() throws IOException {
        this.upstream.publishPackage("one-version", "1.0.0", "1.0.1");
        this.upstream.publishTarball("one-version", "1.0.1", CONTENT);
        final var client = this.connect();
        client.request("GET", "/npm/one-version");
        assertDocument(document("one-version", FULL, NPM, "1.0.0", "1.0.1"), FULL, client.response());
        client.request("GET", "/npm/one-version/-/one-version-1.0.1.tgz");
        client.response().assertComplete(CONTENT);
    }

    /** npm audit is not supported. */
    @Test
    void acceptsNoPost() throws IOException {
        final var client = this.connect();
        client.request("POST", "/npm/-/npm/v1/security/advisories/bulk");
        assertEquals("HTTP/1.1 405 Method Not Allowed", client.head().status());
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void passesOnMissingPackage() throws IOException {
        final var name = packageName();
        this.assertRefused("HTTP/1.1 404 Not Found", "/npm/" + name);
        assertEquals(List.of("/npm/" + name), this.upstream.paths());
    }

    @Test
    void publishesNothingOfWhatIsNoDocument() throws IOException, SQLException {
        final var name = packageName();
        this.upstream.publish("/npm/" + name, "<html></html>".getBytes(StandardCharsets.US_ASCII), FULL);
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/npm/" + name);
        // Awaited, so that no later test's capture takes it.
        this.awaitLine("WARN Security event, no content: RefusedDocumentException: JSON that is not well-formed");
        assertEquals(List.of(), this.cached());
    }

    /** A name is beyond what a parser reads, and nothing of the document is stored or served. */
    @Test
    void refusesDocumentBeyondLimit() throws IOException, SQLException {
        final var name = packageName();
        final var document = "{\"" + "a".repeat(10_001) + "\":\"secret\"}";
        this.upstream.publish("/npm/" + name, document.getBytes(StandardCharsets.US_ASCII), FULL);
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/npm/" + name);
        final var line = this.awaitLine("WARN Security event, no content: RefusedDocumentException: "
                + "A name longer than the 10000 characters allowed");
        assertFalse(line.contains("secret"), line);
        assertEquals(List.of(), this.cached());
    }

    /** The paths of the cached entries. */
    private List<String> cached() throws SQLException {
        try (var connection = this.dataSource.getConnection();
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT path FROM cache_entry ORDER BY path")) {
            final var paths = new ArrayList<String>();
            while (result.next()) {
                paths.add(result.getString(1));
            }
            return paths;
        }
    }

    private static String[] fields(final String field) {
        return field.isEmpty() ? new String[0] : new String[] { field };
    }

    /** Those of a stored document. */
    private static Map<String, String> headers(final byte[] content, final String type) {
        return Capture.ofContent(Map.of("content-type", type, "content-length", Integer.toString(content.length),
                "accept-ranges", "bytes", "etag", Capture.tag(content), "vary", "Accept"));
    }

    private static void assertDocument(final byte[] content, final String type, final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(headers(content, type), response.headers());
        assertEquals(new String(content, StandardCharsets.US_ASCII), response.body());
    }
}
