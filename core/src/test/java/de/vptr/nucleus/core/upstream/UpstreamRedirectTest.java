package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.TestUpstream.IGNORE;
import static de.vptr.nucleus.core.upstream.TestUpstream.LONG;
import static de.vptr.nucleus.core.upstream.TestUpstream.assertContent;
import static de.vptr.nucleus.core.upstream.TestUpstream.assertFails;
import static de.vptr.nucleus.core.upstream.TestUpstream.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;

@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
class UpstreamRedirectTest {

    private static final Optional<Credentials> LOGIN =
            Optional.of(new Credentials("user", new Secret("pässword"), false));
    /** {@code user:pässword} in UTF-8. */
    private static final String AUTHORIZATION = "Authorization: Basic dXNlcjpww6Rzc3dvcmQ=\r\n";

    private static String requestLine(final String head) {
        return head.substring(0, head.indexOf('\r'));
    }

    @ParameterizedTest
    @ValueSource(ints = { 301, 302, 303, 307, 308 })
    void followsRedirectToAllowedHost(final int status) throws IOException, GeneralSecurityException {
        final var path = "/blob/a%2Fb%20c?sig=a%2Bb%3d&x=+%20&y=%7E";
        try (var cdn = TestUpstream.answering(TestUpstream.file("content"));
                var origin = TestUpstream.answering(TestUpstream.redirect(status, cdn.url("cdn.test", path) + "#part"));
                var client = TestUpstream.clientOf(TestUpstream.upstream(origin, cdn, Optional.empty()))) {
            assertContent(client, origin.url("up.test", "/file"));

            assertEquals("GET " + path + " HTTP/1.1", requestLine(cdn.requests().getFirst()));
        }
    }

    @Test
    void followsRelativeRedirect() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.inTurn(TestUpstream.redirect(302, "other?x=1"),
                TestUpstream.redirect(302, "?y=%2F"), TestUpstream.redirect(302, "/top"), TestUpstream.file("content"));
                var client = TestUpstream.clientOf(TestUpstream.upstream(server, server, Optional.empty()))) {
            assertContent(client, server.url("up.test", "/a/b?q=1"));

            assertEquals(
                    List.of("GET /a/b?q=1 HTTP/1.1", "GET /a/other?x=1 HTTP/1.1", "GET /a/other?y=%2F HTTP/1.1",
                            "GET /top HTTP/1.1"),
                    server.requests().stream().map(UpstreamRedirectTest::requestLine).toList());
        }
    }

    /** {@code %1$d} is the port of the allowed host, {@code %2$d} another one. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            https://other.test:%2$d/     | other.test:%2$d: a host that is not allowed
            https://cdn.test:%2$d/       | cdn.test:%2$d: a host that is not allowed
            https://cdn.test./           | cdn.test.:443: a host that is not allowed
            http://cdn.test:%1$d/        | cdn.test:%1$d: not https
            https://me@cdn.test:%1$d/    | cdn.test:%1$d: a login in the URL
            https://@cdn.test:%1$d/      | cdn.test:%1$d: a login in the URL
            https://127.0.0.1:%1$d/      | 127.0.0.1:%1$d: a host that is not allowed
            https://[::1]:%1$d/          | [::1]:%1$d: a host that is not allowed
            https:/cdn.test              | a URL without a host
            https:cdn.test               | a URL without a host
            https://cdn_test:%1$d/       | a URL without a host
            """)
    void refusesForeignTarget(final String template, final String message)
            throws IOException, GeneralSecurityException {
        final var lookups = new ArrayList<String>();
        try (var cdn = TestUpstream.answering(TestUpstream.file("content"));
                var other = TestUpstream.answering(TestUpstream.file("content"));
                var origin = new TestUpstream((self, out) -> TestUpstream.send(out,
                        TestUpstream.redirect(302, template.formatted(cdn.port(), other.port()))));
                var client = new UpstreamClient(TestUpstream.upstream(origin, cdn, LOGIN), IGNORE, host -> {
                    lookups.add(host);
                    return new InetAddress[] { TestUpstream.ADDRESS };
                }, LONG)) {
            final var target = URI.create(template.formatted(cdn.port(), other.port()));
            final var expected = message.formatted(cdn.port(), other.port());

            assertFails(FetchDeniedException.class, expected, client, target);
            assertEquals(List.of(), lookups);
            assertEquals(0, origin.connections());

            // A relative reference cannot express an opaque URL or one without a host: they are absolute already.
            assertFails(FetchDeniedException.class, expected, client, origin.url("up.test", "/file"));
            assertEquals(List.of("up.test"), lookups);
            assertEquals(0, cdn.connections() + other.connections());
        }
    }

    /** A URL of the server with this many characters that ends in a slash. */
    private static URI ofLength(final TestUpstream server, final int length) {
        final var root = server.url("up.test", "/").toString();
        return URI.create(root + "a".repeat(length - root.length() - 1) + "/");
    }

    @Test
    void requestsNoUrlAboveTheLimit() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content")); var client = server.client()) {
            assertContent(client, ofLength(server, 8192));

            assertFails(FetchDeniedException.class, "a URL above 8 KiB", client, ofLength(server, 8193));
            assertEquals(1, server.requests().size());
        }
    }

    /** The target is short, and what it is resolved against is not. */
    @Test
    void followsNoRedirectToUrlAboveTheLimit() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.inTurn(TestUpstream.redirect(302, "b"), TestUpstream.file("content"),
                TestUpstream.redirect(302, "bc")); var client = server.client()) {
            assertContent(client, ofLength(server, 8191));
            assertTrue(requestLine(server.requests().getLast()).endsWith("a/b HTTP/1.1"));

            assertFails(FetchDeniedException.class, "a URL above 8 KiB", client, ofLength(server, 8191));
            assertEquals(3, server.requests().size());
        }
    }

    /** Every other refusal names the host, which can be as long as the URL. */
    @Test
    void namesNoHostOfUrlAboveTheLimit() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content")); var client = server.client()) {
            assertFails(FetchDeniedException.class, "a URL above 8 KiB", client,
                    URI.create("http://" + "a".repeat(8192) + "/"));
        }
    }

    /** An allowed host without a port stands for port 443, and names are compared in any case of letters. */
    @ParameterizedTest
    @ValueSource(strings = { "https://cdn.test/", "HTTPS://CDN.Test:443/", "https://up.test/" })
    void admitsHostInAnyCase(final String url) throws IOException, GeneralSecurityException {
        final var upstream = new Upstream(URI.create("https://up.test/"), Optional.empty(), Set.of(),
                Set.of("cdn.test"), List.of(), List.of(), "up.test");
        try (var client = new UpstreamClient(upstream, IGNORE, host -> {
            throw new UnknownHostException(host);
        }, LONG)) {
            final var failure =
                    assertThrows(UpstreamUnavailableException.class, () -> client.get(URI.create(url), "*/*", 100));

            assertTrue(String.valueOf(failure.getMessage()).endsWith(".test:443: UnknownHostException"),
                    failure.toString());
        }
    }

    @Test
    void refusesAllowedHostWithPrivateAddress() throws IOException, GeneralSecurityException {
        try (var cdn = TestUpstream.answering(TestUpstream.file("content"));
                var origin = TestUpstream.answering(TestUpstream.redirect(302, cdn.url("cdn.test", "/").toString()));
                var client = new UpstreamClient(TestUpstream.upstream(origin, cdn, Optional.empty()), IGNORE,
                        host -> new InetAddress[] {
                                "up.test".equals(host) ? TestUpstream.ADDRESS : InetAddress.ofLiteral("10.0.0.1") },
                        LONG)) {
            // The resolver, which refuses it, is given the name only.
            assertFails(UpstreamUnavailableException.class, "cdn.test:" + cdn.port() + ": RefusedAddressException",
                    client, origin.url("up.test", "/file"));
            assertEquals(0, cdn.connections());
        }
    }

    @Test
    void followsFiveRedirects() throws IOException, GeneralSecurityException {
        final var responses = new ArrayList<>(Collections.nCopies(5, TestUpstream.redirect(302, "/again")));
        responses.add(TestUpstream.file("content"));
        try (var server = TestUpstream.inTurn(responses.toArray(String[]::new));
                var client = TestUpstream.clientOf(TestUpstream.upstream(server, server, Optional.empty()))) {
            assertContent(client, server.url("up.test", "/file"));
        }
    }

    @Test
    void givesUpAfterFiveRedirects() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.redirect(302, "/again"));
                var client = TestUpstream.clientOf(TestUpstream.upstream(server, server, Optional.empty()))) {
            assertFails(IOException.class, "up.test:" + server.port() + ": more than five redirects", client,
                    server.url("up.test", "/file"));
            assertEquals(6, server.requests().size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "Location: ", "Location: /signed url", "Location: https://[signed]/",
            "Location: /one\r\nLocation: /two" })
    void refusesUnreadableLocation(final String location) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.response(302, "", location, "Content-Length: 0"));
                var client = TestUpstream.clientOf(TestUpstream.upstream(server, server, Optional.empty()))) {
            assertFails(IOException.class, "up.test:" + server.port() + ": status 302 with an unreadable Location",
                    client, server.url("up.test", "/file"));
            assertEquals(1, server.requests().size());
        }
    }

    /** The same host on another port is another origin. */
    @ParameterizedTest
    @ValueSource(strings = { "up.test", "cdn.test" })
    void sendsLoginToOriginOnly(final String target) throws IOException, GeneralSecurityException {
        try (var cdn = TestUpstream.answering(TestUpstream.file("content"));
                var origin = TestUpstream.inTurn(TestUpstream.redirect(302, "/moved"),
                        TestUpstream.redirect(302, cdn.url(target, "/").toString()));
                var client = TestUpstream.clientOf(
                        new Upstream(origin.url("up.test", "/"), LOGIN, Set.of(), Set.of(target + ":" + cdn.port()),
                                TestUpstream.loopback(), List.of(TestUpstream.certificate()), "up.test"));
                var answer = client.get(origin.url("up.test", "/file"), "*/*", 100)) {
            assertEquals("content", text(answer));
            assertFalse(answer.fromOrigin());
            assertEquals(cdn.url(target, "/"), answer.url());

            assertEquals(2, origin.requests().size());
            assertTrue(origin.requests().stream().allMatch(head -> head.contains(AUTHORIZATION)));
            assertFalse(cdn.requests().getFirst().contains("Authorization"));
        }
    }

    @Test
    void neverSendsLoginAgainOnTheWayBack() throws IOException, GeneralSecurityException {
        // The two need each other's address, so the CDN's answer is written when it is asked.
        final var back = new ArrayList<URI>();
        try (var cdn = new TestUpstream(
                (self, out) -> TestUpstream.send(out, TestUpstream.redirect(302, back.getFirst().toString())));
                var origin = TestUpstream.inTurn(TestUpstream.redirect(302, cdn.url("cdn.test", "/").toString()),
                        TestUpstream.file("content"));
                var client = TestUpstream.clientOf(TestUpstream.upstream(origin, cdn, LOGIN))) {
            back.add(origin.url("up.test", "/private"));

            try (var answer = client.get(origin.url("up.test", "/file"), "*/*", 100)) {
                assertEquals("content", text(answer));
                assertFalse(answer.fromOrigin());
            }
            // The next call starts afresh.
            try (var answer = client.get(origin.url("up.test", "/next"), "*/*", 100)) {
                assertEquals("content", text(answer));
                assertTrue(answer.fromOrigin());
            }

            assertEquals(List.of(true, false, true),
                    origin.requests().stream().map(head -> head.contains(AUTHORIZATION)).toList());
            assertFalse(cdn.requests().getFirst().contains("Authorization"));
        }
    }

    /** A redirect that stays at the origin leaves the answer the origin's, also one without a body. */
    @ParameterizedTest
    @ValueSource(ints = { 200, 404 })
    void saysThatTheOriginSentTheAnswer(final int status) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.inTurn(TestUpstream.redirect(302, "/moved"), TestUpstream.status(status));
                var client = TestUpstream.clientOf(TestUpstream.upstream(server, server, LOGIN));
                var answer = client.get(server.url("up.test", "/file"), "*/*", 100)) {
            assertTrue(answer.fromOrigin());
            assertEquals(server.url("up.test", "/moved"), answer.url());
        }
    }

    @Test
    void leavesTheLoginOutIfAsked() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content"));
                var client = TestUpstream.clientOf(TestUpstream.upstream(server, server, LOGIN));
                var answer = client.getWithoutLogin(server.url("up.test", "/file"), "*/*", 100)) {
            assertEquals("content", text(answer));
            assertTrue(answer.fromOrigin());
            assertFalse(server.requests().getFirst().contains("Authorization"));
        }
    }

    /** A redirect within the origin does not bring the login back. */
    @Test
    void leavesTheLoginOutAfterRedirectToo() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.inTurn(TestUpstream.redirect(302, "/moved"), TestUpstream.file("content"));
                var client = TestUpstream.clientOf(TestUpstream.upstream(server, server, LOGIN));
                var answer = client.getWithoutLogin(server.url("up.test", "/file"), "*/*", 100)) {
            assertEquals("content", text(answer));
            assertEquals(2, server.requests().size());
            assertTrue(server.requests().stream().noneMatch(head -> head.contains("Authorization")));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 500, 503, 429 })
    void failingRedirectTargetMeansUnavailable(final int status) throws IOException, GeneralSecurityException {
        try (var cdn = TestUpstream.answering(TestUpstream.response(status, "why", "Content-Length: 3"));
                var origin = TestUpstream.answering(TestUpstream.redirect(302, cdn.url("cdn.test", "/").toString()));
                var client = TestUpstream.clientOf(TestUpstream.upstream(origin, cdn, Optional.empty()))) {
            assertFails(UpstreamUnavailableException.class, "cdn.test:" + cdn.port() + ": status " + status, client,
                    origin.url("up.test", "/file"));
        }
    }

    @Test
    void unreachableRedirectTargetMeansUnavailable() throws IOException, GeneralSecurityException {
        try (var origin = new TestUpstream((self, out) -> TestUpstream.send(out,
                TestUpstream.redirect(302, self.url("cdn.test", "/").toString())));
                var client = new UpstreamClient(TestUpstream.upstream(origin, origin, Optional.empty()), IGNORE,
                        host -> new InetAddress[] {
                                "up.test".equals(host) ? TestUpstream.ADDRESS : InetAddress.ofLiteral("127.0.0.2") },
                        LONG)) {
            assertFails(UpstreamUnavailableException.class, "cdn.test:" + origin.port() + ": HttpHostConnectException",
                    client, origin.url("up.test", "/file"));
        }
    }

    /** It would go out as another character, so the upstream would read another path than the one checked. */
    @ParameterizedTest
    @ValueSource(strings = { "/ü", "/日" })
    void refusesUrlOutsideAscii(final String path) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.file("content")); var client = server.client()) {
            assertFails(IOException.class, "up.test:" + server.port() + ": a URL with a character outside ASCII",
                    client, server.url("up.test", path));
            assertEquals(0, server.connections());
        }
    }

    /** The server sends bytes: one for U+00FC here, and the two of U+03A9 in UTF-8, which arrive as two characters. */
    @ParameterizedTest
    @ValueSource(strings = { "/ü", "/Î©" })
    void refusesLocationOutsideAscii(final String path) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.inTurn(TestUpstream.redirect(302, path), TestUpstream.file("content"));
                var client = server.client()) {
            assertFails(IOException.class, "up.test:" + server.port() + ": a URL with a character outside ASCII",
                    client, server.url());
            assertEquals(1, server.requests().size());
        }
    }
}
