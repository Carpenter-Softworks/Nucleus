package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import javax.net.ssl.SSLHandshakeException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Upstream;

class UpstreamFailureTest {

    private static final Duration LONG = Duration.ofSeconds(10);

    private final List<String> rejected = new ArrayList<>();

    private UpstreamClient client(final Upstream upstream, final Duration connect)
            throws GeneralSecurityException, IOException {
        return new UpstreamClient(upstream, (host, cause) -> this.rejected.add(host + " " + cause.getMessage()),
                host -> new InetAddress[] { InetAddress.getLoopbackAddress() }, connect, LONG);
    }

    /** The upstream of this server, which may also send to {@code other.test}, a name its certificate is not for. */
    private static Upstream otherAllowed(final TestUpstream server) {
        return new Upstream(server.url(), Optional.empty(), Set.of("other.test:" + server.port()),
                TestUpstream.loopback(), List.of(TestUpstream.certificate()));
    }

    /** The failure of the request itself, whose text must be exactly this and carry nothing of the library's. */
    private static <T extends IOException> void assertFails(final Class<T> type, final String message,
            final UpstreamClient client, final URI url) {
        final var failure = assertThrows(type, () -> client.get(url, "*/*", 7));
        assertEquals(type, failure.getClass());
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void unknownNameMeansUnavailable() throws IOException, GeneralSecurityException {
        final var url = URI.create("https://up.test/");
        try (var client = new UpstreamClient(TestUpstream.upstream(url), (host, cause) -> {
        }, host -> {
            throw new UnknownHostException(host);
        }, LONG, LONG)) {
            assertFails(UpstreamUnavailableException.class, "up.test:443: UnknownHostException", client, url);
        }
    }

    @Test
    void refusedConnectionMeansUnavailable() throws IOException, GeneralSecurityException {
        final int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        final var url = URI.create("https://up.test:" + port + "/");
        try (var client = this.client(TestUpstream.upstream(url), LONG)) {
            assertFails(UpstreamUnavailableException.class, "up.test:" + port + ": HttpHostConnectException", client,
                    url);
            assertEquals(List.of(), this.rejected);
        }
    }

    @Test
    void reportsCertificateForAnotherName() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.ok(""));
                var client = this.client(otherAllowed(server), LONG)) {
            final var url = server.url("other.test", "/");

            assertFails(UpstreamUnavailableException.class, "other.test:" + server.port() + ": SSLHandshakeException",
                    client, url);

            this.assertRejected("other.test:" + server.port(), "No subject alternative DNS name matching other.test");
            assertEquals(List.of(), server.requests());
        }
    }

    @Test
    void reportsCertificateOfUnknownCa() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.ok(""));
                var client = this.client(
                        new Upstream(server.url(), Optional.empty(), Set.of(), TestUpstream.loopback(), List.of()),
                        LONG)) {
            assertFails(UpstreamUnavailableException.class, "up.test:" + server.port() + ": SSLHandshakeException",
                    client, server.url());

            this.assertRejected("up.test:" + server.port(), "unable to find valid certification path");
            assertEquals(List.of(), server.requests());
        }
    }

    /** The second address could as well have worked, and nobody would have heard of the first. */
    @Test
    void reportsCertificateOfEachAddress() throws IOException, GeneralSecurityException {
        final var loopback = InetAddress.getLoopbackAddress();
        try (var server = TestUpstream.answering(TestUpstream.ok(""));
                var client = new UpstreamClient(otherAllowed(server), (host, cause) -> this.rejected.add(host),
                        host -> new InetAddress[] { loopback, loopback }, LONG, LONG)) {
            assertThrows(UpstreamUnavailableException.class, () -> client.get(server.url("other.test", "/"), "*/*", 7));

            assertEquals(Collections.nCopies(2, "other.test:" + server.port()), this.rejected);
        }
    }

    private void assertRejected(final String host, final String reason) {
        assertEquals(1, this.rejected.size());
        final var line = this.rejected.getFirst();
        assertTrue(line.startsWith(host + " " + SSLHandshakeException.class.getName() + ": "), line);
        assertTrue(line.contains(", caused by ") && line.contains(reason), line);
    }

    @Test
    void silentHandshakeMeansUnavailable() throws IOException, GeneralSecurityException {
        // Accepts the connection in its backlog and never says a word.
        try (var silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final var url = URI.create("https://up.test:" + silent.getLocalPort() + "/");
            try (var client = this.client(TestUpstream.upstream(url), Duration.ofMillis(500))) {
                assertFails(UpstreamUnavailableException.class,
                        "up.test:" + silent.getLocalPort() + ": ConnectTimeoutException", client, url);
            }
        }
    }

    @Test
    void silentHeadMeansUnavailable() throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> self.stall());
                var client = server.client(Duration.ofSeconds(1))) {
            assertFails(UpstreamUnavailableException.class, "up.test:" + server.port() + ": SocketTimeoutException",
                    client, server.url());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 500, 503, 429 })
    void serverErrorsMeanUnavailable(final int status) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.response(status, "why", "Content-Length: 3"));
                var client = server.client()) {
            assertFails(UpstreamUnavailableException.class, "up.test:" + server.port() + ": status " + status, client,
                    server.url());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "HTTP/1.1 200 OK\r\nsigned-url\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: signed-url\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: signed-url\r\n\r\n" })
    void malformedHeadIsNoConnectionError(final String head) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(head); var client = server.client()) {
            assertFails(IOException.class, "up.test:" + server.port() + ": ClientProtocolException", client,
                    server.url());
        }
    }

    /** The library's default limits, which nothing else here checks: too many lines, and one that is too long. */
    @ParameterizedTest
    @CsvSource({ "101, 1", "1, 8192" })
    void refusesHugeHead(final int lines, final int length) throws IOException, GeneralSecurityException {
        final var head = ("X: " + "a".repeat(length) + "\r\n").repeat(lines);
        try (var server = TestUpstream.answering("HTTP/1.1 200 OK\r\n" + head + "Content-Length: 0\r\n\r\n");
                var client = server.client()) {
            assertFails(UpstreamUnavailableException.class, "up.test:" + server.port() + ": MessageConstraintException",
                    client, server.url());
        }
    }

    @Test
    void refusesBodyWithoutLengthOrChunks() throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "content", "Connection: close"));
            out.close();
        }); var client = server.client()) {
            assertFails(IOException.class,
                    "up.test:" + server.port() + ": status 200 with neither a length nor chunking", client,
                    server.url());
        }
    }

    @Test
    void refusesTooLargeContentThatIsDeclared() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.ok("contents")); var client = server.client()) {
            assertFails(IOException.class, "up.test:" + server.port() + ": status 200 with a body larger than allowed",
                    client, server.url());
        }
    }

    @Test
    void refusesTooLargeContentThatIsCounted() throws IOException, GeneralSecurityException {
        final var response = TestUpstream.response(200, "8\r\ncontents\r\n0\r\n\r\n", "Transfer-Encoding: chunked");
        try (var server = TestUpstream.answering(response);
                var client = server.client();
                var answer = client.get(server.url(), "*/*", 7)) {
            assertBodyFails(answer, "up.test:" + server.port() + ": a body larger than allowed");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "Content-Length: 10\r\n\r\ncon", "Transfer-Encoding: chunked\r\n\r\n3\r\ncon\r\n" })
    void cutOffBodyFails(final String rest) throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, "HTTP/1.1 200 OK\r\n" + rest);
            out.close();
        }); var client = server.client(); var answer = client.get(server.url(), "*/*", 100)) {
            final var failure = assertThrows(IOException.class, () -> answer.body().readAllBytes());

            assertTrue(String.valueOf(failure.getMessage()).matches("up.test:\\d+: \\w+Exception"), failure.toString());
            assertNull(failure.getCause());
        }
    }

    @Test
    void stalledBodyFails() throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "con", "Content-Length: 10"));
            self.stall();
        }); var client = server.client(Duration.ofSeconds(1)); var answer = client.get(server.url(), "*/*", 100)) {
            assertBodyFails(answer, "up.test:" + server.port() + ": SocketTimeoutException");
        }
    }

    private static void assertBodyFails(final UpstreamAnswer answer, final String message) {
        final var failure = assertThrows(IOException.class, () -> answer.body().readAllBytes());
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
    }
}
