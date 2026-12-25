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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;

/** Every way a fetch can fail, with a password, a signed query and a path where they could be picked up. */
@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
class UpstreamSecretsTest {

    private static final String PASSWORD = "planted-password";
    private static final String QUERY = "planted-signature";
    private static final String PATH = "planted-path";
    private static final String TARGET = "/" + PATH + "?sig=" + QUERY;

    private final List<String> traces = new ArrayList<>();

    private static String encoded(final String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private void keep(final Throwable failure) {
        final var trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        this.traces.add(trace.toString());
    }

    /** Asks an upstream with a login, whose server gives these answers in turn, and keeps what fails. */
    private void fetchUrl(final String url, final String... responses) throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.inTurn(responses);
                var client = new UpstreamClient(
                        new Upstream(server.url("up.test", "/"),
                                Optional.of(new Credentials("user", new Secret(PASSWORD))),
                                Set.of("cdn.test:" + server.port(), "other.test:" + server.port(), "gone.test",
                                        "private.test"),
                                TestUpstream.loopback(), List.of(TestUpstream.certificate())),
                        (host, cause) -> this.keep(cause), host -> {
                            if ("gone.test".equals(host)) {
                                throw new UnknownHostException(host);
                            }
                            return new InetAddress[] {
                                    InetAddress.ofLiteral("private.test".equals(host) ? "10.0.0.1" : "127.0.0.1") };
                        }, Duration.ofSeconds(10), Duration.ofSeconds(1))) {
            final var target = URI.create(url.replace("PORT", Integer.toString(server.port())));
            try (var answer = client.get(target, "*/*", 7)) {
                answer.body().readAllBytes();
                fail("no failure for " + url);
            } catch (final IOException e) {
                this.keep(e);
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
        this.fetchUrl("http://up.test" + TARGET, TestUpstream.ok(""));
        this.fetchUrl("https:" + TARGET, TestUpstream.ok(""));
        this.fetch(TestUpstream.redirect(302, moved));
        this.fetch(TestUpstream.redirect(302, "https://user:" + PASSWORD + "@up.test" + TARGET));
        this.fetch(TestUpstream.redirect(302, "https://private.test" + TARGET));
        // Unavailable.
        this.fetch(TestUpstream.redirect(302, "https://gone.test" + TARGET));
        this.fetch(TestUpstream.response(503, "", "Content-Length: 0", "Location: " + moved));
        this.fetch("");
        // Refused certificate, which the listener hears of too.
        this.fetchUrl("https://other.test:PORT" + TARGET, TestUpstream.ok(""));
        // Redirects that cannot be followed.
        this.fetch(TestUpstream.redirect(302, moved + " x"));
        this.fetch(TestUpstream.response(302, "", "Location: " + moved, "Location: " + moved, "Content-Length: 0"));
        this.fetch(TestUpstream.redirect(302, TARGET));
        // Answers that cannot be used.
        this.fetch("HTTP/1.1 200 OK\r\n" + moved + "\r\n\r\n");
        this.fetch("HTTP/1.1 200 OK\r\nContent-Length: " + moved + "\r\n\r\n");
        this.fetch(TestUpstream.response(200, "content", "Connection: keep-alive"));
        this.fetch(TestUpstream.ok("too large"));
        this.fetch(TestUpstream.response(200, "8\r\ncontents\r\n0\r\n\r\n", "Transfer-Encoding: chunked"));
        // Bodies that stall or break off.
        this.fetch(TestUpstream.response(200, "con", "Content-Length: 7"));
        this.fetch(TestUpstream.response(200, "3\r\ncon\r\n" + moved + "\r\n", "Transfer-Encoding: chunked"));

        // One each, and the listener's.
        assertEquals(20, this.traces.size(), this.traces::toString);
        for (final var trace : this.traces) {
            for (final var secret : List.of(PASSWORD, encoded(PASSWORD), encoded("user:" + PASSWORD), QUERY, PATH)) {
                assertFalse(trace.contains(secret), trace);
            }
        }
    }
}
