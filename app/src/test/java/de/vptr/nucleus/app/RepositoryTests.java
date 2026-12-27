package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.locks.LockSupport;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import de.vptr.nucleus.app.fill.Capture;
import de.vptr.nucleus.app.fill.LogCapture;
import de.vptr.nucleus.app.fill.WireClient;
import de.vptr.nucleus.app.store.IndexTables;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;

/** What the tests of the repositories of {@link RepositoryUpstream} share: a clean start and requests on the wire. */
abstract class RepositoryTests {

    static final Map<String, String> REFUSED = Map.of("cache-control", "no-store", "content-length", "0");

    @SuppressWarnings("NullAway.Init") // Set by the test resource, see RepositoryUpstream.inject.
    RepositoryUpstream upstream;

    @Inject
    AgroalDataSource dataSource;

    @TestHTTPResource("/")
    URL url;

    LogCapture log;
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

    /** The header fields with which a request of this kind logs in, none for the kind {@code none}. */
    String[] login(final String kind) {
        return switch (kind) {
            case "made-up" -> new String[] { AccessTest.basic(RepositoryUpstream.token()) };
            case "valid" -> new String[] { AccessTest.basic(this.upstream.valid) };
            case "twice" ->
                new String[] { AccessTest.basic(this.upstream.valid), AccessTest.basic(this.upstream.valid) };
            case "expired" -> new String[] { AccessTest.basic(this.upstream.expired) };
            case "unlisted" -> new String[] { AccessTest.basic(this.upstream.unlisted) };
            case "bearer" -> new String[] { "Authorization: Bearer made-up" };
            default -> new String[0];
        };
    }

    WireClient connect() throws IOException {
        return this.closedAfterTheTest(new WireClient(this.url.getPort()));
    }

    /** A client whose requests name this host. */
    WireClient connect(final String host) throws IOException {
        return this.closedAfterTheTest(new WireClient(this.url.getPort(), host));
    }

    private WireClient closedAfterTheTest(final WireClient client) {
        this.clients.add(client);
        return client;
    }

    /** Checks that a GET of this path gets an empty refusal with this status line. */
    void assertRefused(final String status, final String path, final String... fields) throws IOException {
        final var client = this.connect();
        client.request("GET", path, fields);
        final var response = client.response();
        assertEquals(status, response.status());
        assertEquals(REFUSED, response.headers());
    }

    /** Checks that a GET and a HEAD of this path are denied, and that no upstream was asked. */
    void assertDenied(final String path) throws IOException {
        this.assertRefused("HTTP/1.1 403 Forbidden", path);
        final var client = this.connect();
        client.request("HEAD", path);
        assertEquals("HTTP/1.1 403 Forbidden", client.head().status());
        assertEquals(List.of(), this.upstream.paths());
    }

    /** The paths of the cached entries. */
    List<String> cached() throws SQLException {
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

    /** Checks a range and a conditional GET of stored content, which a whole GET answers with these header fields. */
    static void assertRangeAndCondition(final WireClient client, final String path, final String accept,
            final byte[] content, final Map<String, String> headers) throws IOException {
        client.request("GET", path, accept, "Range: bytes=10-19");
        final var part = client.response();
        assertEquals("HTTP/1.1 206 Partial Content", part.status());
        final var expected = new HashMap<>(headers);
        expected.put("content-length", "10");
        expected.put("content-range", "bytes 10-19/" + content.length);
        assertEquals(expected, part.headers());
        assertEquals(new String(content, StandardCharsets.ISO_8859_1).substring(10, 20), part.body());

        client.request("GET", path, accept, "If-None-Match: " + Capture.tag(content));
        final var unchanged = client.head();
        assertEquals("HTTP/1.1 304 Not Modified", unchanged.status());
        expected.remove("content-length");
        expected.remove("content-range");
        expected.remove("accept-ranges");
        assertEquals(expected, unchanged.headers());
    }

    static void assertHeadOf(final byte[] content, final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(Capture.ofContent(Map.of("content-length", Integer.toString(content.length), "accept-ranges",
                "bytes", "etag", Capture.tag(content))), response.headers());
    }

    /** A line can follow its response; the timeout of the class ends a wait for one that never comes. */
    String awaitLine(final String start) {
        while (true) {
            final var line = this.log.entries().stream().filter(entry -> entry.startsWith(start)).findFirst();
            if (line.isPresent()) {
                return line.get();
            }
            LockSupport.parkNanos(1000);
        }
    }

    static byte[] randomBytes(final int length) {
        final var bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        return bytes;
    }
}
