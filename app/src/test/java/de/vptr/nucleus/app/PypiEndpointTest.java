package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.RepositoryUpstream.JSON_PAGE;
import static de.vptr.nucleus.app.RepositoryUpstream.PYPI;
import static de.vptr.nucleus.app.RepositoryUpstream.entry;
import static de.vptr.nucleus.app.RepositoryUpstream.packageName;
import static de.vptr.nucleus.app.RepositoryUpstream.page;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.fill.Capture;
import de.vptr.nucleus.core.digest.Digest;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/**
 * PyPI projects from the request to the upstream and back. First uses stay in the shared database, so each test has
 * projects of its own; those that the configuration denies or names beside a denied one are always published alike.
 */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PypiEndpointTest extends RepositoryTests {

    private static final byte[] CONTENT = randomBytes(1024);
    private static final byte[] METADATA = randomBytes(512);
    private static final String HTML_PAGE = "text/html; charset=utf-8";
    private static final String JSON = "Accept: " + JSON_PAGE;
    /** What pip sends. */
    private static final String PIP = JSON + ", application/vnd.pypi.simple.v1+html; q=0.1, text/html; q=0.01";
    /** What uv sends. */
    private static final String UV = JSON + ", application/vnd.pypi.simple.v1+html;q=0.2, text/html;q=0.01";

    @Test
    void fetchesEachRepresentationOnce() throws IOException, SQLException {
        final var name = packageName();
        final var file = wheel(name);
        this.upstream.publishProject(name, file, CONTENT, METADATA);
        final var client = this.connect();
        for (final var accept : List.of("", "Accept: */*", "Accept: text/html")) {
            client.request("GET", "/pypi/" + name + "/", accept.isEmpty() ? new String[0] : new String[] { accept });
            assertPage(html(name, file), HTML_PAGE, client.response());
        }
        // The values of several header fields count.
        for (final var accept : List.of(PIP, UV, "Accept: text/html\r\n" + JSON)) {
            client.request("GET", "/pypi/" + name + "/", accept);
            assertPage(json(name, file), JSON_PAGE, client.response());
        }
        assertEquals(List.of(pagePath(name), pagePath(name)), this.upstream.paths());
        assertEquals(List.of(JSON_PAGE, JSON_PAGE),
                this.upstream.requests().stream().map(seen -> seen.headers().getFirst("Accept")).toList());
        assertEquals(List.of(name + "/-/html", name + "/-/json"), this.cached());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void variesByAccept(final boolean json) throws IOException {
        final var name = packageName();
        final var file = wheel(name);
        this.upstream.publishProject(name, file, CONTENT, METADATA);
        final var content = json ? json(name, file) : html(name, file);
        this.assertRepresentation("/pypi/" + name + "/", "Accept: " + (json ? JSON_PAGE : "text/html"), content,
                pageHeaders(content, json ? JSON_PAGE : HTML_PAGE));
        assertEquals(List.of(pagePath(name)), this.upstream.paths());
    }

    /** The configuration keeps 1 MiB of pages; by default this one would be asked for only once. */
    @Test
    void asksAgainForPageAboveTheConfiguredMemory() throws IOException {
        final var name = packageName();
        final var file = wheel(name);
        final var listing = page(name, entry(this.upstream.pypiFiles(), file, CONTENT, Optional.empty()));
        final var padded = Arrays.copyOf(listing, listing.length + (1 << 20));
        Arrays.fill(padded, listing.length, padded.length, (byte) ' ');
        this.upstream.publish(pagePath(name), padded, JSON_PAGE);
        this.upstream.publish("/files/" + file, CONTENT);
        final var client = this.connect();

        client.request("GET", "/pypi/" + name + "/" + file);

        assertBody(CONTENT, client.response());
        assertEquals(List.of(pagePath(name), pagePath(name), "/files/" + file), this.upstream.paths());
    }

    /** In both spellings, without a request for the page before. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void servesFileAndItsMetadata(final boolean proxied) throws IOException, SQLException {
        final var name = packageName();
        final var file = wheel(name);
        this.upstream.publishProject(name, file, CONTENT, METADATA);
        final var path = proxied ? proxied(file) : "/pypi/" + name + "/" + file;
        this.assertRepresentation(path, "Accept: */*", CONTENT, headers(CONTENT, "application/x-wheel"));
        assertEquals(List.of(pagePath(name), "/files/" + file), this.upstream.paths());
        this.upstream.forgetRequests();

        this.assertRepresentation(path + ".metadata", JSON, METADATA, headers(METADATA, "text/x-metadata"));
        // The page that was read for the file serves its metadata.
        assertEquals(List.of("/files/" + file + ".metadata"), this.upstream.paths());
        assertEquals(List.of(name + "/" + file, name + "/" + file + "/metadata"), this.cached());
    }

    @Test
    void keepsOneEntryForBothSpellings() throws IOException, SQLException {
        final var name = packageName();
        final var wheel = wheel(name);
        final var archive = name + "-1.0.tar.gz";
        final var other = randomBytes(768);
        this.upstream.publishPage(name, entry(this.upstream.pypiFiles(), wheel, CONTENT, Optional.empty()),
                entry(this.upstream.pypiFiles(), archive, other, Optional.empty()));
        this.upstream.publish("/files/" + wheel, CONTENT);
        this.upstream.publish("/files/" + archive, other);
        final var client = this.connect();
        for (final var path : List.of("/pypi/" + name + "/" + wheel, proxied(wheel))) {
            client.request("GET", path);
            assertBody(CONTENT, client.response());
        }
        for (final var path : List.of(proxied(archive), "/pypi/" + name + "/" + archive)) {
            client.request("GET", path);
            assertBody(other, client.response());
        }
        assertEquals(List.of(pagePath(name), "/files/" + wheel, "/files/" + archive), this.upstream.paths());
        assertEquals(List.of(name + "/" + wheel, name + "/" + archive), this.cached());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", ".metadata" })
    void refusesWrongDigest(final String suffix) throws IOException {
        final var name = packageName();
        final var file = wheel(name);
        this.upstream.publishProject(name, file, CONTENT, METADATA);
        this.upstream.publish("/files/" + file + suffix, randomBytes(100));
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/pypi/" + name + "/" + file + suffix);
        this.awaitLine("WARN Security event");
    }

    /** Case, runs of {@code .}, {@code _} and {@code -}, the final slash and escapes; {@code +} in a file name. */
    @Test
    void takesEverySpelling() throws IOException {
        final var unique = packageName();
        final var name = unique + "-a-b";
        final var file = unique + "-1.0+local-py3-none-any.whl";
        this.upstream.publishProject(name, file, CONTENT, METADATA);
        final var spellings = List.of(name, unique + "_a.b", unique + ".-A__b",
                unique.toUpperCase(Locale.ROOT) + "-A-B", unique + "%2Da%2Eb");
        final var client = this.connect();
        for (final var spelling : spellings) {
            for (final var path : List.of("/pypi/" + spelling, "/pypi/" + spelling + "/")) {
                client.request("GET", path);
                assertPage(html(name, file), HTML_PAGE, client.response());
                client.request("GET", path, JSON);
                assertPage(json(name, file), JSON_PAGE, client.response());
            }
            for (final var written : List.of(file, file.replace("+", "%2B"))) {
                client.request("GET", "/pypi/" + spelling + "/" + written);
                assertBody(CONTENT, client.response());
                client.request("GET", "/pypi/" + spelling + "/" + written + ".metadata");
                assertBody(METADATA, client.response());
            }
        }
        // Once for each representation; the file and its metadata are looked up in what was read last.
        assertEquals(List.of(pagePath(name), pagePath(name), "/files/" + file, "/files/" + file + ".metadata"),
                this.upstream.paths());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/pypi/", "/pypi/-/", "/pypi/-a/", "/pypi/a-/", "/pypi/_a", "/pypi/a~b/", "/pypi/a,b/",
            "/pypi/a/-/json", "/pypi/a/-/html", "/pypi/a/x.tar.gz/", "/pypi/a/x.tar.gz/metadata", "/pypi/a/-x.tar.gz",
            "/pypi/a/.x", "/pypi/a/x,y.whl", "/pypi/a/.metadata", "/pypi/a/x.metadata.metadata", "/pypi/simple/a/",
            "/pypi/-/files/", "/pypi/-/files/ab/", "/pypi/-/files/ab/demo.tar.gz",
            "/pypi/-/files/ab/demo-latest.zip.metadata", "/pypi/-/files/ab/-1.0.tar.gz", "/pypi/-/files/ab/demo.whl" })
    void asksNoUpstreamOutsideTheGrammar(final String path) throws IOException {
        this.assertRefused("HTTP/1.1 404 Not Found", path);
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void leavesOutFileOutsideTheGrammar() throws IOException {
        final var name = packageName();
        final var file = wheel(name);
        final var unnamed = name + "-0.0b0-py27,py36-none-any.whl";
        this.upstream.publishPage(name, entry(this.upstream.pypiFiles(), unnamed, CONTENT, Optional.of(METADATA)),
                entry(this.upstream.pypiFiles(), file, CONTENT, Optional.of(METADATA)));
        final var client = this.connect();
        client.request("GET", "/pypi/" + name + "/");
        assertPage(html(name, file), HTML_PAGE, client.response());
        client.request("GET", "/pypi/" + name + "/", JSON);
        assertPage(json(name, file), JSON_PAGE, client.response());
        this.upstream.forgetRequests();

        this.assertRefused("HTTP/1.1 404 Not Found", "/pypi/" + name + "/" + unnamed);
        this.assertRefused("HTTP/1.1 404 Not Found", "/pypi/" + name + "/" + unnamed + ".metadata");
        assertEquals(List.of(), this.upstream.paths());
    }

    /** A denied project, and a denied file with its metadata, in each spelling that is accepted. */
    @ParameterizedTest
    @ValueSource(strings = { "/pypi/denied-project", "/pypi/denied-project/", "/pypi/Denied_Project",
            "/pypi/DENIED.PROJECT/", "/pypi/denied_.-project/", "/pypi/denied%2Dproject/", "/pypi/denied-project/?a=b",
            "/pypi/denied-project/x-1.0.tar.gz", "/pypi/Denied.Project/x-1.0.tar.gz.metadata",
            "/pypi/one-file/one_file-1.0+local-py3-none-any.whl",
            "/pypi/One_File/one_file-1.0%2Blocal-py3-none-any.whl",
            "/pypi/one.file/one_file-1.0+local-py3-none-any.whl?a=b",
            "/pypi/one-file/one_file-1.0+local-py3-none-any.whl.metadata",
            "/pypi/ONE__FILE/one_file-1.0%2blocal-py3-none-any.whl%2Emetadata",
            "/pypi/-/files/denied_project-1.0.tar.gz", "/pypi/-/files/ab/cd/Denied.Project-1.0.tar.gz.metadata",
            "/pypi/-/files/ab/cd/one_file-1.0+local-py3-none-any.whl",
            "/pypi/-/files/other/one_file-1.0%2Blocal-py3-none-any.whl.metadata",
            "/pypi/-/files/one_file-1%2E0+local-py3-none-any%2Ewhl",
            "/pypi/-/files/ab/one_file-1.0+local-py3-none-any%2Ewhl%2Emetadata",
            "/pypi/-/files/a~b/denied_project-1.0.tar.gz", "/pypi/-/files/@ab%2Fdenied_project-1.0.tar.gz",
            "/pypi/-/files/.ab/one_file-1.0+local-py3-none-any.whl.metadata" })
    void refusesDeniedPathAndAsksNoUpstream(final String path) throws IOException {
        this.assertDenied(path);
    }

    /** The rule for a project covers the representation that is stored under a path of its own. */
    @Test
    void refusesTheJsonPageOfDeniedProject() throws IOException {
        final var client = this.connect();
        client.request("GET", "/pypi/denied-project/", JSON);

        assertEquals("HTTP/1.1 403 Forbidden", client.response().status());
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void servesWhatIsBesideDeniedPath() throws IOException {
        this.upstream.publishProject("denied-projects", "denied_projects-1.0.tar.gz", CONTENT, METADATA);
        this.upstream.publishProject("one-file", "one_file-1.1-py3-none-any.whl", CONTENT, METADATA);
        final var client = this.connect();
        client.request("GET", "/pypi/denied-projects/");
        assertPage(html("denied-projects", "denied_projects-1.0.tar.gz"), HTML_PAGE, client.response());
        client.request("GET", "/pypi/one-file/");
        assertPage(html("one-file", "one_file-1.1-py3-none-any.whl"), HTML_PAGE, client.response());
        client.request("GET", "/pypi/one-file/one_file-1.1-py3-none-any.whl");
        assertBody(CONTENT, client.response());
        client.request("GET", "/pypi/one-file/one_file-1.1-py3-none-any.whl.metadata");
        assertBody(METADATA, client.response());
    }

    @Test
    void acceptsNoPost() throws IOException {
        final var client = this.connect();
        client.request("POST", "/pypi/" + packageName() + "/");
        assertEquals("HTTP/1.1 405 Method Not Allowed", client.head().status());
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void passesOnMissingProject() throws IOException {
        final var name = packageName();
        this.assertRefused("HTTP/1.1 404 Not Found", "/pypi/" + name + "/");
        assertEquals(List.of(pagePath(name)), this.upstream.paths());
    }

    @Test
    void publishesNothingOfWhatIsNoJsonPage() throws IOException, SQLException {
        final var name = packageName();
        this.upstream.publish(pagePath(name), "<html></html>".getBytes(StandardCharsets.US_ASCII), "text/html");
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/pypi/" + name + "/");
        assertEquals(List.of(), this.cached());
    }

    /** Of the page itself and of a file, for which nucleus reads the page. */
    @ParameterizedTest
    @CsvSource({ "'', application/vnd.pypi.simple.v1+json", "'', text/html", "demo-1.0.tar.gz, */*" })
    void logsPageThatIsNotWellFormed(final String file, final String accept) throws IOException, SQLException {
        final var name = packageName();
        this.upstream.publish(pagePath(name), "<html></html>".getBytes(StandardCharsets.US_ASCII), JSON_PAGE);
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/pypi/" + name + "/" + file, "Accept: " + accept);
        // Awaited, so that no later test's capture takes it. Nothing may stand between the reason and the resource.
        this.awaitLine("WARN Security event, no content: RefusedDocumentException: JSON that is not well-formed"
                + "; for ResourceKey[");
        assertEquals(List.of(), this.cached());
    }

    /**
     * Checks HEAD, which fills the cache, then GET, a range and a conditional GET of one representation with these
     * header fields.
     */
    private void assertRepresentation(final String path, final String accept, final byte[] content,
            final Map<String, String> headers) throws IOException {
        final var client = this.connect();
        client.request("HEAD", path, accept);
        final var head = client.head();
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals(headers, head.headers());
        client.request("GET", path, accept);
        final var whole = client.response();
        assertEquals(headers, whole.headers());
        assertBody(content, whole);

        assertRangeAndCondition(client, path, accept, content, headers);
    }

    /** The JSON page as nucleus writes it, which lists this file. */
    private static byte[] json(final String project, final String file) {
        return page(project, entry(PYPI + project + "/", file, CONTENT, Optional.of(METADATA)));
    }

    /** The HTML page as nucleus writes it, which lists this file. */
    private static byte[] html(final String project, final String file) {
        final var metadata = "sha256=" + Digest.sha256Of(METADATA).hex();
        return """
                <!DOCTYPE html>
                <html>
                  <head>
                    <meta name="pypi:repository-version" content="1.4">
                    <title>Links for %1$s</title>
                  </head>
                  <body>
                    <h1>Links for %1$s</h1>
                    <a href="%2$s#sha256=%3$s" data-core-metadata="%4$s" data-dist-info-metadata="%4$s">%5$s</a><br />
                  </body>
                </html>
                """.formatted(project, PYPI + project + "/" + file, Digest.sha256Of(CONTENT).hex(), metadata, file)
                .getBytes(StandardCharsets.US_ASCII);
    }

    private static String wheel(final String project) {
        return project + "-1.0-py3-none-any.whl";
    }

    /** The second spelling of a file, as uv asks a proxy index for it. */
    private static String proxied(final String file) {
        return "/pypi/-/files/ab/cd/ef01/" + file;
    }

    /** The path of a project's page at the upstream. */
    private static String pagePath(final String project) {
        return "/pypi/" + project + "/";
    }

    /** Those of stored content. */
    private static Map<String, String> headers(final byte[] content, final String type) {
        return Capture.ofContent(Map.of("content-type", type, "content-length", Integer.toString(content.length),
                "accept-ranges", "bytes", "etag", Capture.tag(content)));
    }

    private static Map<String, String> pageHeaders(final byte[] content, final String type) {
        final var headers = new HashMap<>(headers(content, type));
        headers.put("vary", "Accept");
        return headers;
    }

    private static void assertPage(final byte[] content, final String type, final Capture response) {
        assertEquals(pageHeaders(content, type), response.headers());
        assertBody(content, response);
    }

    private static void assertBody(final byte[] content, final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(new String(content, StandardCharsets.ISO_8859_1), response.body());
    }
}
