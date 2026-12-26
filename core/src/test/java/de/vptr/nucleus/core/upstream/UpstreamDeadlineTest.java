package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.TestUpstream.IGNORE;
import static de.vptr.nucleus.core.upstream.TestUpstream.LONG;
import static de.vptr.nucleus.core.upstream.TestUpstream.assertContent;
import static de.vptr.nucleus.core.upstream.TestUpstream.assertFails;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.stream.Stream;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The limits for all of a head and all of a body, against servers that stay within the one for each read. */
class UpstreamDeadlineTest {

    private static final Duration LIMIT = Duration.ofSeconds(2);
    /** Only so that a missing limit fails the test instead of hanging it. */
    private static final Duration SAFETY = Duration.ofSeconds(30);
    private static final Duration DRIP = Duration.ofMillis(50);

    private static Arguments server(final String name, final TestUpstream.Handler handler) {
        return arguments(Named.of(name, handler));
    }

    static Stream<Arguments> endsHeadThatTakesTooLong() {
        final var interim = TestUpstream.response(103, "");
        return Stream.of(server("interim answers without a pause", (self, out) -> {
            while (true) {
                TestUpstream.send(out, interim);
            }
        }), server("interim answers, slowly", (self, out) -> TestUpstream.trickle(out, interim, interim, DRIP)),
                server("a head byte by byte",
                        (self, out) -> TestUpstream.trickle(out, "HTTP/1.1 200 OK\r\nX: ", "a", DRIP)),
                // Six of them are more than the limit, each one far less.
                server("slow redirects", (self, out) -> {
                    TestUpstream.pause(Duration.ofMillis(500));
                    TestUpstream.send(out, TestUpstream.redirect(302, "/file"));
                }));
    }

    @ParameterizedTest
    @MethodSource
    void endsHeadThatTakesTooLong(final TestUpstream.Handler slow) throws Exception {
        try (var server = new TestUpstream((self, out) -> {
            if (self.requests().getLast().startsWith("GET /ok ")) {
                TestUpstream.send(out, TestUpstream.file("content"));
            } else {
                slow.answer(self, out);
            }
        }); var client = server.client(new Timeouts(LONG.connect(), LONG.read(), LIMIT, LONG.body()))) {
            assertTimeoutPreemptively(SAFETY, () -> assertFails(UpstreamUnavailableException.class,
                    "up.test:" + server.port() + ": no answer in time", client, server.url()));

            server.awaitClosed();
            assertContent(client, server.url("up.test", "/ok"));
        }
    }

    /** Accepts connections in its backlog and never says a word. All 16 addresses lead to it. */
    @Test
    void triesNoFurtherAddressOnceTheTimeIsUp() throws Exception {
        final var addresses = Collections.nCopies(16, TestUpstream.ADDRESS).toArray(InetAddress[]::new);
        final var timeouts = new Timeouts(Duration.ofSeconds(3), LONG.read(), LIMIT, LONG.body());
        try (var silent = new ServerSocket(0, 50, TestUpstream.ADDRESS)) {
            final var url = URI.create("https://up.test:" + silent.getLocalPort() + "/");
            try (var client =
                    new UpstreamClient(TestUpstream.upstream(url), IGNORE, host -> addresses.clone(), timeouts)) {
                assertTimeoutPreemptively(Duration.ofMinutes(2), () -> assertFails(UpstreamUnavailableException.class,
                        "up.test:" + silent.getLocalPort() + ": no answer in time", client, url));

                // The one the time ran out on, and the one connected before anything could tell.
                final var connections = closedConnections(silent);
                assertTrue(connections >= 1 && connections <= 2, () -> connections + " connections");
            }
        }
    }

    /** How many connections the server was given, all of which the client has closed. */
    private static int closedConnections(final ServerSocket server) throws IOException {
        // Connections are accepted in the order they were made, so this one comes after all of them.
        try (var last = new Socket(TestUpstream.ADDRESS, server.getLocalPort())) {
            for (var count = 0;; count++) {
                try (var connection = server.accept()) {
                    if (connection.getPort() == last.getLocalPort()) {
                        return count;
                    }
                    connection.setSoTimeout((int) SAFETY.toMillis());
                    try {
                        connection.getInputStream().transferTo(OutputStream.nullOutputStream());
                    } catch (final SocketException expected) {
                        // A reset closes it, too.
                    }
                }
            }
        }
    }

    @Test
    void givesSmallBodyOnlyTheTimeOfTheHead() throws Exception {
        try (var server = new TestUpstream((self, out) -> TestUpstream.trickle(out,
                TestUpstream.response(200, "", "Content-Length: " + UpstreamClient.SMALL_BODY), "a", DRIP));
                var client = server.client(new Timeouts(LONG.connect(), LONG.read(), LIMIT, Duration.ofHours(1)));
                var answer = client.get(server.url(), "*/*", UpstreamClient.SMALL_BODY)) {
            assertBodyTooLong(server, answer);
        }
    }

    private static void assertBodyTooLong(final TestUpstream server, final UpstreamAnswer answer)
            throws InterruptedException {
        final var failure = assertTimeoutPreemptively(SAFETY,
                () -> assertThrows(BrokenBodyException.class, () -> answer.body().readAllBytes()));

        assertEquals("up.test:" + server.port() + ": the body took too long", failure.getMessage());
        // Before the answer is closed, which would end the connection too.
        server.awaitClosed();
    }

    static Stream<Arguments> endsBodyThatTakesTooLong() {
        return Stream.of(
                server("a chunk size that never ends, within one read",
                        (self, out) -> TestUpstream.trickle(out,
                                TestUpstream.response(200, "1;", "Transfer-Encoding: chunked"), "a", DRIP)),
                server("a steady body that is too slow", (self, out) -> TestUpstream.trickle(out,
                        TestUpstream.response(200, "", "Content-Length: 100000"), "a", DRIP)));
    }

    @ParameterizedTest
    @MethodSource
    void endsBodyThatTakesTooLong(final TestUpstream.Handler slow) throws Exception {
        try (var server = new TestUpstream(slow);
                var client = server.client(new Timeouts(LONG.connect(), LONG.read(), LONG.answer(), LIMIT));
                var answer = client.get(server.url(), "*/*", UpstreamClient.SMALL_BODY + 1)) {
            assertBodyTooLong(server, answer);
        }
    }
}
