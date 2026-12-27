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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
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

    @TestHTTPResource("/")
    URL url;

    @Inject
    @Location("status.html")
    Template status;

    private LogCapture log;
    private final List<WireClient> clients = new ArrayList<>();

    @BeforeEach
    void open() {
        this.log = new LogCapture();
    }

    @AfterEach
    void close() throws IOException {
        for (final var client : this.clients) {
            client.close();
        }
        this.clients.clear();
        this.log.close();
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
    @ValueSource(strings = { "/nothing", "/assets", "/assets/ui.css/", "/npm" })
    void findsNoOtherPage(final String path) throws IOException {
        assertAnswer("404 Not Found", TEXT, NOT_FOUND, this.send("GET", path, PROVEN));
    }

    @ParameterizedTest
    @CsvSource({ "/, true", "/assets/ui.css, true", "/nothing, true", "/, false" })
    void answersHeadWithoutBody(final String path, final boolean proven) throws IOException {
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
        for (final var path : List.of("/", "/assets/ui.css", "/nothing")) {
            assertAnswer("403 Forbidden", TEXT, REFUSAL, this.send("GET", path, sent));
        }
        final var line = "WARN Refused a request for the UI from 203.0.113.7: " + reason;
        assertEquals(List.of(line, line, line), this.log.entries());
        assertFalse(this.log.entries().toString().contains(presented));
    }

    @Test
    void takesNoLoginForProof() throws IOException {
        final var login = "Authorization: Basic "
                + Base64.getEncoder().encodeToString(("admin:" + PROOF).getBytes(StandardCharsets.US_ASCII));
        assertAnswer("403 Forbidden", TEXT, REFUSAL, this.send("GET", "/", login));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/", "/assets/ui.css" })
    void ignoresProofOnRepositoryHost(final String path) throws IOException {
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
