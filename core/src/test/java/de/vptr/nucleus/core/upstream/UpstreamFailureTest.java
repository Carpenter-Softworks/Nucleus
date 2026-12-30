package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.TestUpstream.LONG;
import static de.vptr.nucleus.core.upstream.TestUpstream.LOOPBACK;
import static de.vptr.nucleus.core.upstream.TestUpstream.assertFails;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.RefusedContentException;

@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
class UpstreamFailureTest {

    private final List<String> refused = new ArrayList<>();

    private UpstreamClient client(final Upstream upstream, final Lookup lookup, final Timeouts timeouts)
            throws GeneralSecurityException, IOException {
        return new UpstreamClient(upstream,
                (host, cause) -> this.refused
                        .add(host + " " + cause.getClass().getSimpleName() + ": " + cause.getMessage()),
                lookup, timeouts);
    }

    /** The upstream of this server, which may also send to {@code other.test}, a name its certificate is not for. */
    private static Upstream otherAllowed(final TestUpstream server) {
        return new Upstream(server.url(), Optional.empty(), Set.of(), Set.of("other.test:" + server.port()),
                TestUpstream.loopback(), List.of(TestUpstream.certificate()), "up.test");
    }

    @Test
    void unknownNameMeansUnavailable() throws IOException, GeneralSecurityException {
        final var url = URI.create("https://up.test/");
        try (var client = this.client(TestUpstream.upstream(url), host -> {
            throw new UnknownHostException(host);
        }, LONG)) {
            assertFails(UpstreamUnavailableException.class, "up.test:443: UnknownHostException", client, url);
        }
    }

    /** The server holds its port on 127.0.0.1, so nothing else can take it for every address. */
    @Test
    void refusedConnectionMeansUnavailable() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file(""));
                var client = this.client(TestUpstream.upstream(server.url()),
                        host -> new InetAddress[] { InetAddress.ofLiteral("127.0.0.2") }, LONG)) {
            assertFails(UpstreamUnavailableException.class, "up.test:" + server.port() + ": HttpHostConnectException",
                    client, server.url());
            assertEquals(List.of(), this.refused);
        }
    }

    /** One such address refuses the name, although the server listens at the other. The next mirror may be asked. */
    @Test
    void reportsRefusedAddress() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content"));
                var client = this.client(TestUpstream.upstream(server.url()),
                        host -> new InetAddress[] { TestUpstream.ADDRESS, InetAddress.ofLiteral("10.0.0.1") }, LONG)) {
            assertFails(UpstreamUnavailableException.class, "up.test:" + server.port() + ": RefusedAddressException",
                    client, server.url());

            assertEquals(List.of(
                    "up.test:" + server.port() + " RefusedAddressException: up.test: 10.0.0.1 is not a public address"),
                    this.refused);
            assertEquals(0, server.connections());
        }
    }

    @Test
    void reportsCertificateForAnotherName() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file(""));
                var client = this.client(otherAllowed(server), LOOPBACK, LONG)) {
            final var url = server.url("other.test", "/");

            assertFails(UpstreamUnavailableException.class, "other.test:" + server.port() + ": SSLHandshakeException",
                    client, url);

            this.assertRefused("other.test:" + server.port(), "No subject alternative DNS name matching other.test");
            assertEquals(List.of(), server.requests());
        }
    }

    /** The listener gets the host in ASCII. */
    @ParameterizedTest
    @ValueSource(strings = { "up.test", "xn--bcher-kva.test" })
    void reportsCertificateOfUnknownCa(final String host) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file(""));
                var client = this.client(new Upstream(server.url(host, "/"), Optional.empty(), Set.of(), Set.of(),
                        TestUpstream.loopback(), List.of(), host), LOOPBACK, LONG)) {
            assertFails(UpstreamUnavailableException.class, host + ":" + server.port() + ": SSLHandshakeException",
                    client, server.url(host, "/"));

            this.assertRefused(host + ":" + server.port(), "unable to find valid certification path");
            assertEquals(List.of(), server.requests());
        }
    }

    /** The second address could as well have worked, and nobody would have heard of the first. */
    @Test
    void reportsCertificateOfEachAddress() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file(""));
                var client = this.client(otherAllowed(server),
                        host -> new InetAddress[] { TestUpstream.ADDRESS, TestUpstream.ADDRESS }, LONG)) {
            assertThrows(UpstreamUnavailableException.class, () -> client.get(server.url("other.test", "/"), "*/*", 7));

            assertEquals(2, this.refused.size());
            assertTrue(this.refused.stream().allMatch(line -> line.startsWith("other.test:" + server.port() + " ")));
        }
    }

    private void assertRefused(final String host, final String reason) {
        assertEquals(1, this.refused.size());
        final var line = this.refused.getFirst();
        assertTrue(line.startsWith(host + " SSLHandshakeException: ") && line.contains(reason), line);
    }

    @Test
    void silentHandshakeMeansUnavailable() throws IOException, GeneralSecurityException {
        // Accepts the connection in its backlog and never says a word.
        try (var silent = new ServerSocket(0, 1, TestUpstream.ADDRESS)) {
            final var url = URI.create("https://up.test:" + silent.getLocalPort() + "/");
            final var timeouts = new Timeouts(Duration.ofMillis(500), LONG.read(), LONG.answer(), LONG.body());
            try (var client = this.client(TestUpstream.upstream(url), LOOPBACK, timeouts)) {
                assertFails(UpstreamUnavailableException.class,
                        "up.test:" + silent.getLocalPort() + ": ConnectTimeoutException", client, url);
            }
        }
    }

    @Test
    void silentHeadMeansUnavailable() throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> self.stall());
                var client = server.client(TestUpstream.reading(Duration.ofSeconds(1)))) {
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
            assertFails(IOException.class, "up.test:" + server.port() + ": MessageConstraintException", client,
                    server.url());
        }
    }

    /** A head that was cut off looks complete, so this is what it can end up as, too. */
    @ParameterizedTest
    @ValueSource(strings = { "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\ncontent",
            "HTTP/1.1 200 OK\r\nContent-Type: text/pl" })
    void neitherLengthNorChunksMeansUnavailable(final String response) throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, response);
            out.close();
        }); var client = server.client()) {
            assertFails(UpstreamUnavailableException.class,
                    "up.test:" + server.port() + ": neither a length nor chunking", client, server.url());
        }
    }

    @Test
    void refusesTooLargeContentThatIsDeclared() throws Exception {
        try (var server = TestUpstream.answering(TestUpstream.file("contents")); var client = server.client()) {
            assertFails(RefusedContentException.class, "up.test:" + server.port() + ": a body larger than allowed",
                    client, server.url());
            server.awaitClosed();
        }
    }

    @Test
    void refusesTooLargeContentThatIsCounted() throws IOException, GeneralSecurityException {
        final var response = TestUpstream.response(200, "8\r\ncontents\r\n0\r\n\r\n", "Transfer-Encoding: chunked");
        try (var server = TestUpstream.answering(response);
                var client = server.client();
                var answer = client.get(server.url(), "*/*", 7)) {
            assertBodyFails(RefusedContentException.class, answer,
                    "up.test:" + server.port() + ": a body larger than allowed");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "Content-Length: 10\r\n\r\ncon", "Transfer-Encoding: chunked\r\n\r\n3\r\ncon\r\n" })
    void cutOffBodyFails(final String rest) throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, "HTTP/1.1 200 OK\r\n" + rest);
            out.close();
        }); var client = server.client(); var answer = client.get(server.url(), "*/*", 100)) {
            final var failure = assertThrows(BrokenBodyException.class, () -> answer.body().readAllBytes());

            assertTrue(String.valueOf(failure.getMessage()).matches("up.test:\\d+: \\w+Exception"), failure.toString());
            assertNull(failure.getCause());
        }
    }

    @Test
    void stalledBodyFails() throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "con", "Content-Length: 10"));
            self.stall();
        });
                var client = server.client(TestUpstream.reading(Duration.ofSeconds(1)));
                var answer = client.get(server.url(), "*/*", 100)) {
            assertBodyFails(BrokenBodyException.class, answer, "up.test:" + server.port() + ": SocketTimeoutException");
        }
    }

    @Test
    void closedClientIsNoConnectionError() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file(""))) {
            final var client = server.client();
            client.close();

            assertFails(IOException.class, "up.test:" + server.port() + ": IllegalStateException", client,
                    server.url());
        }
    }

    @Test
    void interruptWhileWaitingForTheHeadStays() throws Exception {
        final var asked = new CountDownLatch(1);
        try (var server = new TestUpstream((self, out) -> {
            asked.countDown();
            self.stall();
        }); var client = server.client()) {
            final var failure = new CompletableFuture<IOException>();
            final var interrupted = new AtomicBoolean();
            final var thread = Thread.ofVirtual().start(() -> {
                final var thrown = assertThrows(IOException.class, () -> client.get(server.url(), "*/*", 7));
                interrupted.set(Thread.currentThread().isInterrupted());
                failure.complete(thrown);
            });

            assertTrue(asked.await(1, TimeUnit.MINUTES));
            thread.interrupt();

            assertEquals(InterruptedIOException.class, failure.get(1, TimeUnit.MINUTES).getClass());
            assertTrue(interrupted.get());
        }
    }

    @Test
    void interruptWhileReadingTheBodyStays() throws Exception {
        final var reading = new CountDownLatch(1);
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "con", "Content-Length: 10"));
            self.stall();
        }); var client = server.client(); var answer = client.get(server.url(), "*/*", 100)) {
            final var failure = new CompletableFuture<IOException>();
            final var interrupted = new AtomicBoolean();
            final var thread = Thread.ofVirtual().start(() -> {
                final var thrown = assertThrows(IOException.class, () -> {
                    answer.body().readNBytes(3);
                    reading.countDown();
                    answer.body().read();
                });
                interrupted.set(Thread.currentThread().isInterrupted());
                failure.complete(thrown);
            });

            assertTrue(reading.await(1, TimeUnit.MINUTES));
            thread.interrupt();

            final var thrown = failure.get(1, TimeUnit.MINUTES);
            assertEquals(InterruptedIOException.class, thrown.getClass(), thrown.toString());
            assertTrue(String.valueOf(thrown.getMessage()).matches("up.test:\\d+: \\w+Exception"), thrown.toString());
            assertNull(thrown.getCause());
            assertTrue(interrupted.get());
        }
    }

    @Test
    void closingTheClientEndsReadOfOpenBody() throws Exception {
        // No limit can end the read within this test.
        final var hour = Duration.ofHours(1);
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "con", "Content-Length: 10"));
            self.stall();
        })) {
            final var client = server.client(new Timeouts(LONG.connect(), hour, LONG.answer(), hour));
            try (var answer = client.get(server.url(), "*/*", UpstreamClient.SMALL_BODY + 1)) {
                assertEquals(3, answer.body().readNBytes(3).length);
                final var failure = new CompletableFuture<IOException>();
                Thread.ofVirtual()
                        .start(() -> failure.complete(assertThrows(IOException.class, () -> answer.body().read())));

                client.close();

                assertTrue(String.valueOf(failure.get(1, TimeUnit.MINUTES).getMessage()).startsWith("up.test:"));
            }
        }
    }

    private static void assertBodyFails(final Class<? extends IOException> type, final UpstreamAnswer answer,
            final String message) {
        final var failure = assertThrowsExactly(type, () -> answer.body().readAllBytes());
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
    }
}
