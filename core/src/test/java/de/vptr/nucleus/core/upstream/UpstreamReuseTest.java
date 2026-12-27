package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.TestUpstream.assertContent;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.apache.hc.core5.io.CloseMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import de.vptr.nucleus.core.parse.UnpackedEntry;
import de.vptr.nucleus.core.parse.Zips;

/** Which connections are kept for the next request. */
class UpstreamReuseTest {

    static Stream<String> keepsConnectionAfterShortBody() {
        final var chunked = "5\r\nmoved\r\n0\r\n\r\n";
        return Stream.of(TestUpstream.redirect(302, "/next"),
                TestUpstream.response(302, "moved", "Location: /next", "Content-Length: 5"),
                TestUpstream.response(302, chunked, "Location: /next", "Transfer-Encoding: chunked"),
                TestUpstream.response(404, "why", "Content-Length: 3"),
                TestUpstream.response(404, "a".repeat(8 * 1024), "Content-Length: " + 8 * 1024));
    }

    @ParameterizedTest
    @MethodSource
    void keepsConnectionAfterShortBody(final String first) throws Exception {
        try (var server = TestUpstream.inTurn(first, TestUpstream.file("content")); var client = server.client()) {
            try (var answer = client.get(server.url(), "*/*", 100)) {
                answer.body().readAllBytes();
            }
            assertContent(client, server.url());

            assertEquals(1, server.connections());
        }
    }

    /** The names make the archive's directory larger than what is read along with the entry. */
    @Test
    void keepsConnectionAfterArchiveReadThroughOneEntry() throws Exception {
        final var archive = Zips.zip(List.of(Map.entry("content.xml", "<r/>"), Map.entry("a".repeat(2000), "")));
        final var body = new String(archive, StandardCharsets.ISO_8859_1);
        try (var server = TestUpstream.inTurn(TestUpstream.file(body), TestUpstream.file("content"));
                var client = server.client()) {
            try (var answer = client.get(server.url(), "*/*", archive.length);
                    var entry = new UnpackedEntry(answer.body(), "content.xml")) {
                entry.readAllBytes();
            }
            assertContent(client, server.url());

            assertEquals(1, server.connections());
        }
    }

    @Test
    void dropsConnectionWithLongBody() throws Exception {
        final var length = 8 * 1024 + 1;
        final var missing = TestUpstream.response(404, "a".repeat(length), "Content-Length: " + length);
        try (var server = TestUpstream.inTurn(missing, TestUpstream.file("content")); var client = server.client()) {
            try (var answer = client.get(server.url(), "*/*", 100)) {
                assertEquals(404, answer.status());
                server.awaitClosed();
            }
            assertContent(client, server.url());

            assertEquals(2, server.connections());
        }
    }

    @Test
    void followsRedirectWhoseBodyBreaksOff() throws Exception {
        try (var server = new TestUpstream((self, out) -> {
            if (self.requests().size() == 1) {
                TestUpstream.send(out, TestUpstream.response(302, "mov", "Location: /next", "Content-Length: 10"));
                out.close();
            } else {
                TestUpstream.send(out, TestUpstream.file("content"));
            }
        }); var client = server.client()) {
            assertContent(client, server.url());

            assertEquals(2, server.connections());
        }
    }

    /** The library closes them after an {@code Error} in a request, such as memory running out. */
    @Test
    void goesOnAfterTheLibraryClosedItsConnections() throws Exception {
        try (var server = TestUpstream.answering(TestUpstream.file("content")); var client = server.client()) {
            assertContent(client, server.url());
            client.connections().close(CloseMode.IMMEDIATE);

            assertContent(client, server.url());
            assertContent(client, server.url());
            assertEquals(2, server.connections());
        }
    }

    @Test
    void noticesThatTheServerClosedTheConnection() throws Exception {
        try (var server = new TestUpstream((self, out) -> {
            // Without "Connection: close", so the client keeps it.
            TestUpstream.send(out, TestUpstream.file("content"));
            out.close();
        }); var client = server.client()) {
            assertContent(client, server.url());
            server.awaitClosed();

            assertContent(client, server.url());
            assertEquals(2, server.connections());
        }
    }
}
