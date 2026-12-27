package de.vptr.nucleus.app.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.sql.DataSource;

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
import de.vptr.nucleus.app.npm.NpmRepositories;
import de.vptr.nucleus.app.store.IndexTables;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;

/** The web UI on the wire, with the {@code ui} of the test configuration. */
@QuarkusTest
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UiPagesTest {

    private static final String HOST = "ui.example.org";
    private static final String PROOF = "nucleus_ui_" + "ab".repeat(32);
    private static final String PROVEN = "Nucleus-UI-Proof: " + PROOF;
    /** So that the log line names an address that does not depend on the machine. */
    private static final String FORWARDED = "X-Forwarded-For: 203.0.113.7";
    private static final String REFUSAL =
            "nucleus got no proof that the proxy asked for a login. See \"The web UI\" in docs/deployment.md.";
    private static final String NOT_FOUND = "nucleus has no such page.";
    private static final String HTML = "text/html;charset=UTF-8";
    private static final String CSS = "text/css;charset=UTF-8";
    private static final String TEXT = "text/plain;charset=UTF-8";
    /** The application runs in the JVM of the test. */
    private static final String STARTED =
            Display.time(Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()));
    private static final String SHA256 = "ab".repeat(32);

    /** A page of every kind, and one that is none. */
    private static final List<String> PATHS = List.of("/", "/assets/ui.css", "/nothing", "/cache", "/browse/npm/");
    private static final String INVALID = "The parameter \"after\" is not valid.";
    private static final String UNANSWERED = "The cache index did not answer in time.";

    private static final Pattern NEXT_PAGE = Pattern.compile("<a href=\"([^\"]*+)\">Next page</a>");

    @TestHTTPResource("/")
    URL url;

    @Inject
    @Location("status.html")
    Template status;

    @Inject
    @Location("cache.html")
    Template cache;

    @Inject
    @Location("browse.html")
    Template browse;

    @Inject
    DataSource dataSource;

    @Inject
    NpmRepositories npm;

    private LogCapture log;
    private final List<WireClient> clients = new ArrayList<>();

    @BeforeEach
    void open() throws SQLException {
        IndexTables.empty(this.dataSource);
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

    @Test
    void sendsStatusPage() throws IOException {
        final var response = this.send("GET", "/", PROVEN);
        assertAnswer("200 OK", HTML, response.body(), response);
        final var page = response.body();
        // "no answer": no test that shares this configuration asks the mirror.
        for (final var part : List.of("<h1>nucleus</h1>", "<p>Running since " + STARTED + "</p>",
                "<p>Downloads from upstreams: 0 running, at most 32 at once</p>", "<p>Store: at most 1 GiB</p>",
                "<p>At its start nucleus found nothing to remove from the store.</p>", "<th scope=\"row\">npm</th>",
                "<td>npm</td>", "<td>https://npm.example.org/</td>", "<td>anonymous</td>", "<td>none of its own</td>",
                "<td>registry.example.net</td>", "<td class=\"nowrap\">no answer and no failure since the start</td>",
                "What goes wrong with a file after its answer began is not noticed here: ")) {
            assertTrue(page.contains(part), part);
        }
        assertTrue(page.endsWith("</html>\n"), page);
        assertEquals(List.of(), this.log.entries());
    }

    @Test
    void sendsStylesheet() throws IOException {
        final var response = this.send("GET", "/assets/ui.css", PROVEN);
        assertAnswer("200 OK", CSS, Files.readString(Path.of("src/main/resources/ui/ui.css")), response);
        assertEquals(List.of(), this.log.entries());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/nothing", "/assets", "/assets/ui.css/", "/npm", "/cache/", "/browse", "/browse/",
            "/browse/npm", "/browse/npm/", "/browse/nothing/" })
    void findsNoOtherPage(final String path) throws IOException {
        assertAnswer("404 Not Found", TEXT, NOT_FOUND, this.send("GET", path, PROVEN));
    }

    @ParameterizedTest
    @CsvSource({ "/, true", "/assets/ui.css, true", "/nothing, true", "/, false", "/cache, true", "/browse/npm/, true",
            "/cache, false", "/browse/npm/, false" })
    void answersHeadWithoutBody(final String path, final boolean proven) throws IOException, SQLException {
        this.cached("a/b");
        final var fields = proven ? new String[] { PROVEN } : new String[0];
        final var get = this.send("GET", path, fields);
        final var client = this.connect();
        client.requestOf(HOST, "HEAD", path, fields);
        final var head = client.head();
        assertEquals(get.status(), head.status());
        assertEquals(get.headers(), head.headers());
        // What follows the head would be read as the start of the next response.
        client.requestOf(HOST, "GET", "/nothing", PROVEN);
        assertAnswer("404 Not Found", TEXT, NOT_FOUND, client.response());
    }

    @ParameterizedTest
    @CsvSource({ "none, no single proof header", "twice, no single proof header",
            "another form, a proof of another form", "a token, a proof of another form", "unknown, an unknown proof" })
    void refusesWithoutProof(final String kind, final String reason) throws IOException {
        final var presented = switch (kind) {
            case "another form" -> "made-up-value";
            case "a token" -> "nucleus_" + "cd".repeat(32);
            case "unknown" -> "nucleus_ui_" + "cd".repeat(32);
            default -> PROOF;
        };
        final var field = "Nucleus-UI-Proof: " + presented;
        final var fields = switch (kind) {
            case "none" -> Stream.of(FORWARDED);
            case "twice" -> Stream.of(FORWARDED, field, field);
            default -> Stream.of(FORWARDED, field);
        };
        final var sent = fields.toArray(String[]::new);
        for (final var path : PATHS) {
            assertAnswer("403 Forbidden", TEXT, REFUSAL, this.send("GET", path, sent));
        }
        final var line = "WARN Refused a request for the UI from 203.0.113.7: " + reason;
        assertEquals(Collections.nCopies(PATHS.size(), line), this.log.entries());
        assertFalse(this.log.entries().toString().contains(presented));
    }

    @Test
    void takesNoLoginForProof() throws IOException {
        final var login = "Authorization: Basic "
                + Base64.getEncoder().encodeToString(("admin:" + PROOF).getBytes(StandardCharsets.US_ASCII));
        assertAnswer("403 Forbidden", TEXT, REFUSAL, this.send("GET", "/", login));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/", "/assets/ui.css", "/browse/npm/" })
    void ignoresProofOnRepositoryHost(final String path) throws IOException, SQLException {
        this.cached("a/b");
        final var client = this.connect();
        client.request("GET", path, PROVEN);
        final var response = client.response();
        assertEquals("HTTP/1.1 404 Not Found", response.status());
        assertEquals(Map.of("cache-control", "no-store", "content-length", "0"), response.headers());
        assertEquals("", response.body());
    }

    @Test
    void escapesValues() {
        final var reason = "<script>alert(1)</script>\"'&";
        final var page = new StatusPage("since", "0", "16", "1 GiB", "recovery", List.of(),
                List.of(new StatusPage.MirrorRow("npm", "a.example.net", "", reason)));
        final var rendered = this.status.data("page", page).render();
        assertTrue(rendered.contains("<td>&lt;script&gt;alert(1)&lt;/script&gt;&quot;&#39;&amp;</td>"), rendered);
        assertFalse(rendered.contains("<script"), rendered);
    }

    /** The value of every cell is another one, so that none can be in another's place. */
    @Test
    void placesEveryValueOfTheCache() {
        final var rendered = this.cache.data("page", new CachePage("stored", "quota",
                List.of(new CachePage.RepositoryRow("<a>", "/link/", "entries", "size", "latest", "earlier")),
                List.of(new CachePage.RepositoryRow("<b>", "", "entries of b", "size of b", "latest of b", "unshown")),
                List.of(new CachePage.FeedRow("nvd", "feed", "<date>", "fetched", "meta fetched", "denied by <rule>")),
                List.of("<bare>"))).render();
        assertEquals(
                List.of(List.of("Repository", "Entries", "Size", "Latest fetch", "Of an earlier upstream"),
                        List.of("&lt;a&gt;", "entries", "size", "latest", "earlier"),
                        List.of("Repository", "Entries", "Size", "Latest fetch"),
                        List.of("&lt;b&gt;", "entries of b", "size of b", "latest of b"),
                        List.of("Repository", "Feed", "Date of the newest stored copy", "Copy fetched", ".meta fetched",
                                "Denied"),
                        List.of("nvd", "feed", "&lt;date&gt;", "fetched", "meta fetched", "denied by &lt;rule&gt;")),
                HtmlTables.rows(rendered));
        for (final var part : List.of("<p>Store: stored of at most quota</p>", "<a href=\"/link/\">&lt;a&gt;</a>",
                "<p>No feed of &lt;bare&gt; is stored for its current upstream.</p>")) {
            assertTrue(rendered.contains(part), rendered);
        }
    }

    @Test
    void placesEveryValueOfTheListing() {
        final var rendered = this.browse
                .data("page",
                        new BrowsePage("npm", "a/", "/up/",
                                List.of(new BrowsePage.Row("<name>", "", "entries", "size", "latest", "verification",
                                        "type", "sha256", "used", "denied by <rule>")),
                                "/next/?after=&'", "/start/"))
                .render();
        assertEquals(List.of(
                List.of("Name", "Denied", "Entries", "Size", "Latest fetch", "Verification", "Content type", "SHA-256",
                        "Last used"),
                List.of("&lt;name&gt;", "denied by &lt;rule&gt;", "entries", "size", "latest", "verification", "type",
                        "sha256", "used")),
                HtmlTables.rows(rendered));
        for (final var part : List.of("<a href=\"/up/\">Level above</a>",
                "<a href=\"/start/\">Start of the listing</a>", "<a href=\"/next/?after=&amp;&#39;\">Next page</a>")) {
            assertTrue(rendered.contains(part), rendered);
        }
    }

    @Test
    void sendsCachePage() throws IOException, SQLException {
        this.cached("a/b");
        final var response = this.send("GET", "/cache", PROVEN);
        assertAnswer("200 OK", HTML, response.body(), response);
        for (final var part : List.of("<title>nucleus: cache</title>", "<a href=\"/\">Status</a>",
                "<a href=\"/cache\">Cache</a>", "<p>Store: 5 bytes of at most 1 GiB</p>",
                "<th scope=\"row\"><a href=\"/browse/npm/\">npm</a></th>")) {
            assertTrue(response.body().contains(part), part);
        }
        assertFalse(response.body().contains("not configured"), response.body());
        assertFalse(response.body().contains("NVD"), response.body());
        assertFalse(response.body().contains(this.identity()), response.body());
        assertEquals(List.of(), this.log.entries());
    }

    @Test
    void keepsStatusTitle() throws IOException {
        assertTrue(this.send("GET", "/", PROVEN).body().contains("<title>nucleus</title>"));
    }

    /** Names and a content type as no request could store them, and one whose link needs escaping. */
    @Test
    void escapesWhatTheIndexHolds() throws IOException, SQLException {
        this.cached("x&'y/<script>\"'&", "<script>\"'&/file", "x&'y/d&'/file");
        IndexTables.update(this.dataSource, "UPDATE cache_entry SET content_type = ?", "<script>\"'&");
        this.cachedAs("<gone>\"'&", "other", "file");
        final var escaped = "&lt;script&gt;&quot;&#39;&amp;";

        final var root = this.send("GET", "/browse/npm/", PROVEN).body();
        assertTrue(root.contains("<th scope=\"row\">" + escaped + "/</th>"), root);
        assertTrue(root.contains("<a href=\"/browse/npm/x&amp;&#39;y/\">x&amp;&#39;y/</a>"), root);

        final var below = this.send("GET", "/browse/npm/x&'y/", PROVEN).body();
        for (final var part : List.of("<title>nucleus: npm/x&amp;&#39;y/</title>", "<td>" + escaped + "</td>",
                "<th scope=\"row\">" + escaped + "</th>", "<a href=\"/browse/npm/x&amp;&#39;y/d&amp;&#39;/\">")) {
            assertTrue(below.contains(part), part);
        }
        final var deeper = this.send("GET", "/browse/npm/x&'y/d&'/", PROVEN).body();
        assertTrue(deeper.contains("<a href=\"/browse/npm/x&amp;&#39;y/\">Level above</a>"), deeper);
        final var later = this.send("GET", "/browse/npm/x&'y/?after=%3C", PROVEN).body();
        assertTrue(later.contains("<a href=\"/browse/npm/x&amp;&#39;y/\">Start of the listing</a>"), later);

        final var cache = this.send("GET", "/cache", PROVEN).body();
        assertTrue(cache.contains("<th scope=\"row\">&lt;gone&gt;&quot;&#39;&amp;</th>"), cache);
        for (final var page : List.of(root, below, deeper, later, cache)) {
            for (final var raw : List.of("<script", "<gone", "x&'y", "d&'", this.identity())) {
                assertFalse(page.contains(raw), page);
            }
        }
    }

    @Test
    void pagesThroughEveryNameByTheLinks() throws IOException, SQLException {
        final var names = new ArrayList<>(List.of("a b", "a&b", "a+b", "a%b", "a#b", "a=b"));
        for (var i = 0; i < 250; i++) {
            names.add("name-%03d".formatted(i));
        }
        this.cached(names.toArray(String[]::new));
        final var row = Pattern.compile("<th scope=\"row\">([^<]*+)</th>");
        final var listed = new ArrayList<String>();
        var path = "/browse/npm/";
        var pages = 0;
        while (!path.isEmpty()) {
            final var response = this.send("GET", path, PROVEN);
            assertEquals("HTTP/1.1 200 OK", response.status());
            final var body = response.body();
            row.matcher(body).results().map(found -> found.group(1).replace("&amp;", "&")).forEach(listed::add);
            assertEquals(pages > 0, body.contains("<a href=\"/browse/npm/\">Start of the listing</a>"));
            path = nextPage(body);
            pages++;
        }
        assertEquals(3, pages);
        assertEquals(names.stream().sorted().toList(), listed);
        // A cursor after which nothing follows.
        assertAnswer("404 Not Found", TEXT, NOT_FOUND, this.send("GET", "/browse/npm/?after=z", PROVEN));
    }

    /** By the last name of a page: a cursor that the link's encoding would garble would repeat or skip names. */
    @ParameterizedTest
    @ValueSource(strings = { "a b", "a&b", "a+b", "a%b" })
    void goesOnAfterTheNameInTheLink(final String last) throws IOException, SQLException {
        final var names = new ArrayList<String>();
        for (var i = 0; i < 99; i++) {
            names.add("0-%03d".formatted(i));
        }
        names.add(last);
        // Directly after it, so that a cursor past the right one skips it.
        names.add(last + "!");
        this.cached(names.toArray(String[]::new));
        final var first = this.send("GET", "/browse/npm/", PROVEN).body();
        final var second = this.send("GET", nextPage(first), PROVEN).body();
        assertEquals(List.of(last.replace("&", "&amp;") + "!"),
                HtmlTables.rows(second).stream().skip(1).map(List::getFirst).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = { "a%00", "%0A", "%7F", "%C2%85" })
    void refusesCursor(final String after) throws IOException, SQLException {
        this.cached("a");
        assertAnswer("400 Bad Request", TEXT, INVALID, this.send("GET", "/browse/npm/?after=" + after, PROVEN));
        assertEquals(List.of(), this.log.entries());
    }

    /**
     * The server refuses a query with a broken escape on every host before any of nucleus's code runs, so this answer
     * has neither a text nor the UI's header fields.
     */
    @ParameterizedTest
    @ValueSource(strings = { "%zz", "%", "%4" })
    void leavesBrokenEscapeToTheServer(final String after) throws IOException {
        final var path = "/browse/npm/?after=" + after;
        final var repository = this.connect();
        repository.request("GET", path);
        for (final var response : List.of(this.send("GET", path, PROVEN), this.send("GET", path),
                repository.response())) {
            assertEquals("HTTP/1.1 400 Bad Request", response.status());
            assertEquals(Map.of("content-length", "0"), response.headers());
            assertEquals("", response.body());
        }
        // UiCheck logs a request without a proof.
        assertEquals(List.of(), this.log.entries());
    }

    @Test
    void refusesTooLongCursor() throws IOException, SQLException {
        this.cached("b");
        final var longest = "a".repeat(1000);
        assertEquals("HTTP/1.1 200 OK", this.send("GET", "/browse/npm/?after=" + longest, PROVEN).status());
        assertAnswer("400 Bad Request", TEXT, INVALID, this.send("GET", "/browse/npm/?after=a" + longest, PROVEN));
    }

    @Test
    void leavesTheTimeOfLastUse() throws IOException, SQLException {
        this.cached("a/b", "c");
        IndexTables.update(this.dataSource, "UPDATE cache_entry SET accessed_at = now() - ?::interval", "2 hours");
        final var before = IndexTables.lastUse(this.dataSource);
        for (final var path : List.of("/cache", "/browse/npm/", "/browse/npm/a/")) {
            assertEquals("HTTP/1.1 200 OK", this.send("GET", path, PROVEN).status());
        }
        assertEquals(before, IndexTables.lastUse(this.dataSource));
    }

    /** Two reads wait for a lock on the tables, so a third request finds no place to read. */
    @Test
    void saysThatTheIndexDidNotAnswer() throws Exception {
        this.cached("a");
        try (var locking = this.dataSource.getConnection(); var statement = locking.createStatement()) {
            locking.setAutoCommit(false);
            statement.execute("LOCK TABLE blob, cache_entry IN ACCESS EXCLUSIVE MODE");
            final var held = new ArrayList<WireClient>();
            for (final var path : List.of("/cache", "/browse/npm/")) {
                final var client = this.connect();
                client.requestOf(HOST, "GET", path, PROVEN);
                held.add(client);
            }
            IndexTables.awaitWaitingStatements(this.dataSource, held.size());
            for (final var path : List.of("/cache", "/browse/npm/")) {
                assertAnswer("503 Service Unavailable", TEXT, UNANSWERED, this.send("GET", path, PROVEN));
            }
            // Refused without a proof before anything is read.
            assertAnswer("403 Forbidden", TEXT, REFUSAL, this.send("GET", "/cache", FORWARDED));
            locking.rollback();
            for (final var client : held) {
                assertEquals("HTTP/1.1 200 OK", client.response().status());
            }
        }
        assertEquals(List.of("WARN Refused a request for the UI from 203.0.113.7: no single proof header"),
                this.log.entries());
    }

    private String identity() {
        return Objects.requireNonNull(this.npm.upstreams().get("npm"));
    }

    /** Records these paths as cached by the repository npm, all with one content of 5 bytes. */
    private void cached(final String... paths) throws SQLException {
        for (final var path : paths) {
            this.cachedAs("npm", this.identity(), path);
        }
    }

    private void cachedAs(final String repository, final String upstream, final String path) throws SQLException {
        IndexTables.update(this.dataSource, "INSERT INTO blob (sha256, size) VALUES (?, 5) ON CONFLICT DO NOTHING",
                SHA256);
        IndexTables.update(this.dataSource,
                "INSERT INTO cache_entry (repository, upstream, path, sha256, verification) "
                        + "VALUES (?, ?, ?, ?, 'VERIFIED')",
                repository, upstream, path, SHA256);
    }

    /** Where the link to the next page leads; empty without one. */
    private static String nextPage(final String page) {
        return NEXT_PAGE.matcher(page).results().map(found -> found.group(1)).findFirst().orElse("");
    }

    private WireClient connect() throws IOException {
        final var client = new WireClient(this.url.getPort());
        this.clients.add(client);
        return client;
    }

    /** The response to a request for the UI's host. */
    private Capture send(final String method, final String path, final String... fields) throws IOException {
        final var client = this.connect();
        client.requestOf(HOST, method, path, fields);
        return client.response();
    }

    /** Checks status, body and that the header fields are exactly those of the UI. */
    private static void assertAnswer(final String status, final String type, final String body,
            final Capture response) {
        assertEquals("HTTP/1.1 " + status, response.status());
        final var length = response.body().getBytes(StandardCharsets.ISO_8859_1).length;
        assertEquals(Map.of("content-security-policy",
                "default-src 'none'; style-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
                "x-content-type-options", "nosniff", "cross-origin-resource-policy", "same-origin", "cache-control",
                "no-store", "content-type", type, "content-length", Integer.toString(length)), response.headers());
        assertEquals(body, response.body());
    }
}
