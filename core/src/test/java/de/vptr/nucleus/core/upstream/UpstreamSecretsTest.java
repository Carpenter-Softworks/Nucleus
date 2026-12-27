package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;

/**
 * Ways a fetch can fail, with a password, a token, a signed query, a path and a service where they could be picked up.
 */
@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
class UpstreamSecretsTest {

    private static final String PASSWORD = "planted-password";
    private static final String QUERY = "planted-signature";
    private static final String PATH = "planted-path";
    private static final String TARGET = "/" + PATH + "?sig=" + QUERY;

    private static final String TOKEN = "planted-token";
    private static final String REALM = "planted-realm";
    private static final String SERVICE = "planted-service";

    private final List<String> traces = new ArrayList<>();
    /** With {@code PORT} for the port of the server, which is another one each time. */
    private final List<String> messages = new ArrayList<>();

    private static String encoded(final String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private void keep(final Throwable failure, final int port) {
        this.messages.add(String.valueOf(failure.getMessage()).replace(Integer.toString(port), "PORT"));
        final var trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        this.traces.add(trace.toString());
    }

    /** Asks an upstream with a login, whose server gives these answers in turn, and keeps what fails. */
    private void fetchUrl(final String url, final String... responses) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.inTurn(responses);
                var client =
                        new UpstreamClient(
                                new Upstream(server.url("up.test", "/"),
                                        Optional.of(new Credentials("user", new Secret(PASSWORD), false)), Set.of(),
                                        Set.of("cdn.test:" + server.port(), "other.test:" + server.port(), "gone.test",
                                                "private.test"),
                                        TestUpstream.loopback(), List.of(TestUpstream.certificate()),
                                        "up.test:" + server.port()),
                                (host, cause) -> this.keep(cause, server.port()), host -> {
                                    if ("gone.test".equals(host)) {
                                        throw new UnknownHostException(host);
                                    }
                                    return new InetAddress[] { "private.test".equals(host)
                                            ? InetAddress.ofLiteral("10.0.0.1") : TestUpstream.ADDRESS };
                                }, TestUpstream.reading(Duration.ofSeconds(1)))) {
            final var target = URI.create(url.replace("PORT", Integer.toString(server.port())));
            try (var answer = client.get(target, "*/*", 7)) {
                answer.body().readAllBytes();
                fail("no failure for " + url);
            } catch (final IOException e) {
                this.keep(e, server.port());
            }
        }
    }

    private void fetch(final String... responses) throws IOException, GeneralSecurityException {
        this.fetchUrl("https://up.test:PORT" + TARGET, responses);
    }

    @Test
    void noFailureShowsSecrets() throws IOException, GeneralSecurityException {
        final var moved = "https://cdn.test/" + PATH + "?sig=" + QUERY;
        // Denied: the first URL, and each kind of target.
        this.fetchUrl("http://up.test" + TARGET, TestUpstream.file(""));
        this.fetchUrl("https:" + TARGET, TestUpstream.file(""));
        this.fetch(TestUpstream.redirect(302, moved));
        this.fetch(TestUpstream.redirect(302, "https://user:" + PASSWORD + "@up.test" + TARGET));
        // Unavailable; the listener hears of the refused address too.
        this.fetch(TestUpstream.redirect(302, "https://private.test" + TARGET));
        this.fetch(TestUpstream.redirect(302, "https://gone.test" + TARGET));
        this.fetch(TestUpstream.response(503, "", "Content-Length: 0", "Location: " + moved));
        this.fetch("");
        // Refused certificate, which the listener hears of too.
        this.fetchUrl("https://other.test:PORT" + TARGET, TestUpstream.file(""));
        // Redirects that cannot be followed.
        this.fetch(TestUpstream.redirect(302, moved + " x"));
        this.fetch(TestUpstream.response(302, "", "Location: " + moved, "Location: " + moved, "Content-Length: 0"));
        this.fetch(TestUpstream.redirect(302, TARGET));
        // Answers that cannot be used.
        this.fetch("HTTP/1.1 200 OK\r\n" + moved + "\r\n\r\n");
        this.fetch("HTTP/1.1 200 OK\r\nContent-Length: " + moved + "\r\n\r\n");
        this.fetch(TestUpstream.response(200, "content", "Connection: keep-alive"));
        this.fetch(TestUpstream.file("too large"));
        this.fetch(TestUpstream.response(200, "8\r\ncontents\r\n0\r\n\r\n", "Transfer-Encoding: chunked"));
        // Bodies that stall or break off.
        this.fetch(TestUpstream.response(200, "con", "Content-Length: 7"));
        this.fetch(TestUpstream.response(200, "3\r\ncon\r\n" + moved + "\r\n", "Transfer-Encoding: chunked"));

        // One each, and the listener's two.
        assertEquals(
                List.of("up.test:443: not https", "a URL without a host", "cdn.test:443: a host that is not allowed",
                        "up.test:443: a login in the URL", "private.test: 10.0.0.1 is not a public address",
                        "private.test:443: RefusedAddressException", "gone.test:443: UnknownHostException",
                        "up.test:PORT: status 503", "up.test:PORT: SocketTimeoutException",
                        "(certificate_unknown) No subject alternative DNS name matching other.test found.",
                        "other.test:PORT: SSLHandshakeException",
                        "up.test:PORT: status 302 with an unreadable Location",
                        "up.test:PORT: status 302 with an unreadable Location",
                        "up.test:PORT: more than five redirects", "up.test:PORT: neither a length nor chunking",
                        "up.test:PORT: ClientProtocolException", "up.test:PORT: neither a length nor chunking",
                        "up.test:PORT: a body larger than allowed", "up.test:PORT: a body larger than allowed",
                        "up.test:PORT: SocketTimeoutException", "up.test:PORT: MalformedChunkCodingException"),
                this.messages);
        for (final var trace : this.traces) {
            for (final var secret : List.of(PASSWORD, encoded(PASSWORD), encoded("user:" + PASSWORD), QUERY, PATH)) {
                assertFalse(trace.contains(secret), trace);
            }
        }
    }

    /** Asks a registry with a login, which has its tokens made at its own host, and keeps what fails. */
    private void pull(final TestUpstream server) throws IOException, GeneralSecurityException {
        final var upstream = new Upstream(server.url("up.test", "/"),
                Optional.of(new Credentials("user", new Secret(PASSWORD), false)), Set.of(), Set.of(),
                TestUpstream.loopback(), List.of(TestUpstream.certificate()), "up.test:" + server.port());
        try (var mirrors = new Mirrors(List.of(upstream),
                one -> new UpstreamClient(one, TestUpstream.IGNORE, TestUpstream.LOOPBACK,
                        TestUpstream.reading(Duration.ofSeconds(1))),
                InstantSource.system());
                var answer = mirrors.ask(mirror -> mirror.getForScope("repository:a:pull", PATH, "*/*", 7))) {
            answer.body().readAllBytes();
            this.messages.add("status " + answer.status());
        } catch (final IOException e) {
            this.keep(e, server.port());
        }
    }

    /** A registry that gives this answer to every request. */
    private void pull(final String response) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(response)) {
            this.pull(server);
        }
    }

    /** A 401 whose challenge names this realm and the planted service. */
    private static String asking(final String realm) {
        return TestUpstream.asking("Bearer realm=\"" + realm + "\",service=\"" + SERVICE + "\"");
    }

    @Test
    void noFailureOfTokenFlowShowsSecrets() throws IOException, GeneralSecurityException {
        final String elsewhere;
        try (var other = TestUpstream.answering(TestUpstream.file(""))) {
            elsewhere = "up.test:" + other.port();
            // The challenge, and ways to refuse its realm.
            this.pull(TestUpstream.asking("Bearer realm=\"" + REALM + "\",realm=\"" + SERVICE + "\""));
            this.pull(TestUpstream.asking("Basic, Bearer realm=" + REALM));
            this.pull(asking(other.url("up.test", "/" + REALM + "?sig=" + QUERY).toString()));
            this.pull(asking("https://up.test/" + REALM + " " + QUERY));
            this.pull(asking("/" + REALM));
            assertEquals(0, other.connections());
        }
        // At the registry's own host, which is the token service here.
        this.pullWithOwnRealm("#" + QUERY, List.of());
        this.pullWithOwnRealm("?sig=" + QUERY, List.of());
        this.pullWithOwnRealm("/tök", List.of());
        // From here on the realm is one that is asked.
        final var token = TestUpstream.file("{\"token\":\"" + TOKEN + "\"}");
        for (final var answers : List.of(List.of(TestUpstream.status(503)), List.of(TestUpstream.status(401)),
                List.of(TestUpstream.response(200, "{", "Content-Length: 7")),
                List.of(TestUpstream.file("{\"token\":\"" + TOKEN)),
                List.of(TestUpstream.file("{\"token\":\"" + TOKEN + " x\"}")), List.of(token, TestUpstream.status(503)),
                List.of(token, TestUpstream.file("too large")), List.of(token, asking("/" + REALM)))) {
            this.pullWithTokenService(answers);
        }

        final var asked = "up.test:PORT: ";
        final var answer = asked + "an answer to a request for a token ";
        assertEquals(List.of(asked + "a Bearer challenge that cannot be read",
                asked + "a Bearer challenge that cannot be read",
                elsewhere + ": a token realm at another host than tokenHost", asked + "a token realm that is no URL",
                "a URL without a host", asked + "a token realm with a query or a fragment",
                asked + "a token realm with a query or a fragment", asked + "a URL with a character outside ASCII",
                asked + "status 503", asked + "status 401 to a request for a token", asked + "SocketTimeoutException",
                answer + "that cannot be read", answer + "without a usable one", asked + "status 503",
                asked + "a body larger than allowed", "status 401"), this.messages);
        for (final var text : Stream.concat(this.messages.stream(), this.traces.stream()).toList()) {
            for (final var secret : List.of(PASSWORD, encoded(PASSWORD), encoded("user:" + PASSWORD), TOKEN, REALM,
                    SERVICE, QUERY, PATH)) {
                assertFalse(text.contains(secret), text);
            }
        }
    }

    private void pullWithTokenService(final List<String> answers) throws IOException, GeneralSecurityException {
        this.pullWithOwnRealm("", answers);
    }

    /**
     * A registry that names itself in its challenge, with this behind the path of the realm, and then gives these
     * answers.
     */
    private void pullWithOwnRealm(final String end, final List<String> answers)
            throws IOException, GeneralSecurityException {
        final var given = new AtomicInteger();
        try (var server = TestUpstream.byHead((head, out) -> {
            final var next = given.getAndIncrement();
            // The Host header of the request holds the port.
            TestUpstream.send(out,
                    next == 0 ? asking("https://" + head.split("Host: ", 2)[1].split("\r\n", 2)[0] + "/" + REALM + end)
                            : answers.get(next - 1));
        })) {
            this.pull(server);
        }
    }
}
