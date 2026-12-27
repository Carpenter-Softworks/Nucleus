package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.TestUpstream.IGNORE;
import static de.vptr.nucleus.core.upstream.TestUpstream.LONG;
import static de.vptr.nucleus.core.upstream.TestUpstream.assertFails;
import static de.vptr.nucleus.core.upstream.TestUpstream.text;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.AddressRange;
import de.vptr.nucleus.core.config.Upstream;

@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
class UpstreamClientTest {

    /** A client with the real resolver and the given exceptions to the public addresses. */
    private static UpstreamClient realClient(final URI url, final List<AddressRange> permitted)
            throws GeneralSecurityException, IOException {
        return new UpstreamClient(new Upstream(url, Optional.empty(), Set.of(), Set.of(), permitted,
                List.of(TestUpstream.certificate()), url.getRawAuthority()), IGNORE, Duration.ofMinutes(1));
    }

    @Test
    void refusesNameThatResolvesToLoopback() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content"));
                var client = realClient(server.url("localhost", "/"), List.of())) {
            assertFails(UpstreamUnavailableException.class, "localhost:" + server.port() + ": RefusedAddressException",
                    client, server.url("localhost", "/"));

            assertEquals(0, server.connections());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "127.0.0.1", "[::1]" })
    void refusesAddressInTheUrl(final String address) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content"));
                var client = realClient(server.url(address, "/"), List.of())) {
            assertFails(UpstreamUnavailableException.class, address + ":" + server.port() + ": RefusedAddressException",
                    client, server.url(address, "/"));

            assertEquals(0, server.connections());
        }
    }

    @Test
    void reachesLoopbackThatIsPermitted() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content"));
                var client = realClient(server.url("localhost", "/"), TestUpstream.loopback());
                var answer = client.get(server.url("localhost", "/"), "*/*", 100)) {
            assertEquals("content", text(answer));
        }
    }

    @Test
    void connectsOnlyToTheCheckedAddresses() throws IOException, GeneralSecurityException {
        final var lookups = new AtomicInteger();
        try (var server = TestUpstream.answering(TestUpstream.file("content"));
                var client = new UpstreamClient(TestUpstream.upstream(server.url()), IGNORE,
                        host -> new InetAddress[] { lookups.incrementAndGet() == 1 ? TestUpstream.ADDRESS
                                : InetAddress.ofLiteral("10.0.0.1") },
                        LONG);
                var answer = client.get(server.url(), "*/*", 100)) {
            assertEquals("content", text(answer));
            assertEquals(1, lookups.get());
        }
    }

    @Test
    void reachesHostWithUmlaut() throws IOException, GeneralSecurityException {
        final var lookups = new ArrayList<String>();
        try (var server = TestUpstream.answering(TestUpstream.file("content"));
                var client = new UpstreamClient(TestUpstream.upstream(server.url("xn--bcher-kva.test", "/")), IGNORE,
                        host -> {
                            lookups.add(host);
                            return new InetAddress[] { TestUpstream.ADDRESS };
                        }, LONG);
                var answer = client.get(server.url("xn--bcher-kva.test", "/"), "*/*", 100)) {
            assertEquals("content", text(answer));
            assertEquals(List.of("xn--bcher-kva.test"), lookups);
            assertTrue(server.requests().getFirst().contains("Host: xn--bcher-kva.test:" + server.port() + "\r\n"));
        }
    }

    @Test
    void triesTheNextAddress() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content"));
                var client = new UpstreamClient(TestUpstream.upstream(server.url()), IGNORE,
                        host -> new InetAddress[] { InetAddress.ofLiteral("127.0.0.2"), TestUpstream.ADDRESS }, LONG);
                var answer = client.get(server.url(), "*/*", 100)) {
            assertEquals("content", text(answer));
        }
    }

    @Test
    void sendsExactlyTheseHeaders() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file(""));
                var client = server.client();
                var answer = client.get(server.url("up.test", "/a/b?c=d"), "text/html", 100)) {
            assertEquals(200, answer.status());
            assertEquals(server.url("up.test", "/a/b?c=d"), answer.url());
            assertEquals(
                    String.join("\r\n", "GET /a/b?c=d HTTP/1.1", "Accept: text/html", "Accept-Encoding: identity",
                            "Host: up.test:" + server.port(), "Connection: keep-alive", "User-Agent: nucleus", "", ""),
                    server.requests().getFirst());
        }
    }

    @Test
    void sendsNoCookieBack() throws IOException, GeneralSecurityException {
        final var response = TestUpstream.response(200, "", "Content-Length: 0", "Set-Cookie: session=1");
        try (var server = TestUpstream.answering(response); var client = server.client()) {
            try (var answer = client.get(server.url(), "*/*", 100)) {
                assertEquals(Map.of("content-length", "0"), answer.headers());
            }
            client.get(server.url(), "*/*", 100).close();

            assertTrue(server.requests().stream().noneMatch(head -> head.contains("Cookie")));
        }
    }

    @Test
    void leavesCompressedContentAlone() throws IOException, GeneralSecurityException {
        final var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write("content".getBytes(StandardCharsets.UTF_8));
        }
        final var compressed = bytes.toByteArray();
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out,
                    TestUpstream.response(200, "", "Content-Length: " + compressed.length, "Content-Encoding: gzip"));
            out.write(compressed);
            out.flush();
        }); var client = server.client(); var answer = client.get(server.url(), "*/*", 100)) {
            assertEquals("gzip", answer.headers().get("content-encoding"));
            assertArrayEquals(compressed, answer.body().readAllBytes());
        }
    }

    /** The body, which is larger than allowed, is nobody's business: the status is what counts. */
    @ParameterizedTest
    @ValueSource(ints = { 206, 302, 401, 403, 404, 410 })
    void returnsOtherAnswers(final int status) throws IOException, GeneralSecurityException {
        final var response = TestUpstream.response(status, "why", "Content-Length: 3", "X-Twice: a", "x-twice: b");
        try (var server = TestUpstream.answering(response);
                var client = server.client();
                var answer = client.get(server.url(), "*/*", 2)) {
            assertEquals(status, answer.status());
            assertEquals(server.url(), answer.url());
            assertEquals("a, b", answer.headers().get("x-twice"));
            assertEquals(OptionalLong.of(0), answer.length());
            assertEquals("", text(answer));
        }
    }

    @Test
    void returnsOtherAnswerWithoutLengthOrChunks() throws IOException, GeneralSecurityException {
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, TestUpstream.response(404, "why", "Connection: close"));
            out.close();
        }); var client = server.client(); var answer = client.get(server.url(), "*/*", 2)) {
            assertEquals(404, answer.status());
            assertEquals("close", answer.headers().get("connection"));
            assertEquals(OptionalLong.of(0), answer.length());
            assertEquals("", text(answer));
        }
    }

    @Test
    void returnsBodilessAnswer() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.response(304, "", "ETag: \"a\""));
                var client = server.client();
                var answer = client.get(server.url(), "*/*", 100)) {
            assertEquals(304, answer.status());
            assertEquals("\"a\"", answer.headers().get("etag"));
            assertEquals(OptionalLong.of(0), answer.length());
            assertEquals("", text(answer));
        }
    }

    @Test
    void skipsInterimAnswer() throws IOException, GeneralSecurityException {
        final var interim = TestUpstream.response(103, "", "Link: </style>");
        try (var server = TestUpstream.answering(interim + TestUpstream.file("content"));
                var client = server.client();
                var answer = client.get(server.url(), "*/*", 100)) {
            assertEquals(200, answer.status());
            assertEquals(Map.of("content-length", "7"), answer.headers());
            assertEquals("content", text(answer));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "Content-Length: 7\r\n\r\ncontent",
            "Transfer-Encoding: chunked\r\n\r\n7\r\ncontent\r\n0\r\n\r\n" })
    void acceptsContentOfExactlyTheLimit(final String rest) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering("HTTP/1.1 200 OK\r\n" + rest);
                var client = server.client();
                var answer = client.get(server.url(), "*/*", 7)) {
            assertEquals("content", text(answer));
        }
    }

    @Test
    void reusesConnectionThatWasReadToTheEnd() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content")); var client = server.client()) {
            for (var i = 0; i < 2; i++) {
                try (var answer = client.get(server.url(), "*/*", 100)) {
                    assertEquals('c', answer.body().read());
                    assertEquals("ontent", text(answer));
                    assertEquals(-1, answer.body().read());
                }
            }

            assertEquals(1, server.connections());
        }
    }

    @Test
    void hasNoConnectionLimitOfItsOwn() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content")); var client = server.client()) {
            final var open = new ArrayList<UpstreamAnswer>();
            for (var i = 0; i < 26; i++) {
                open.add(client.get(server.url(), "*/*", 100));
            }

            assertEquals(26, server.connections());
            for (final var answer : open) {
                assertEquals("content", text(answer));
                answer.close();
            }
        }
    }

    @Test
    void closingEarlyDropsTheConnection() throws Exception {
        final var length = 1L << 30;
        final var written = new CompletableFuture<Long>();
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "", "Content-Length: " + length));
            final var block = new byte[1 << 16];
            var sent = 0L;
            try {
                while (sent < length) {
                    out.write(block);
                    sent += block.length;
                }
            } finally {
                written.complete(sent);
            }
        }); var client = server.client()) {
            try (var answer = client.get(server.url(), "*/*", length)) {
                assertEquals(0, answer.body().read());
            }

            assertTrue(written.get(1, TimeUnit.MINUTES) < length / 4);
        }
    }

    @Test
    void slowBodyGoesOn() throws IOException, GeneralSecurityException {
        final var content = "0123456789";
        try (var server = new TestUpstream((self, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "", "Content-Length: " + content.length()));
            for (var i = 0; i < content.length(); i++) {
                // In all longer than the limits for one read and for the head, each pause far shorter.
                TestUpstream.pause(Duration.ofMillis(250));
                TestUpstream.send(out, content.substring(i, i + 1));
            }
        });
                var client = server.client(
                        new Timeouts(LONG.connect(), Duration.ofSeconds(2), Duration.ofSeconds(2), LONG.body()));
                // Allowed more than a small body, which would get the head's time.
                var answer = client.get(server.url(), "*/*", UpstreamClient.SMALL_BODY + 1)) {
            assertEquals(content, text(answer));
        }
    }
}
