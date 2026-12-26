package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.TestUpstream.IGNORE;
import static de.vptr.nucleus.core.upstream.TestUpstream.ok;
import static de.vptr.nucleus.core.upstream.TestUpstream.response;
import static de.vptr.nucleus.core.upstream.TestUpstream.text;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Closeable;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;

class MirrorsTest {

    /** Reads the file {@code a} of a mirror. */
    private static final Mirrors.Question<String> READ = mirror -> {
        try (var answer = mirror.get("a", "*/*", 100)) {
            return answer.status() + " " + text(answer);
        }
    };

    private static Upstream mirrorAt(final TestUpstream server, final String path) {
        return TestUpstream.upstream(server.url("up.test", path));
    }

    /** Mirrors whose names all lead to the loopback address. */
    private static Mirrors mirrors(final Upstream... upstreams) throws GeneralSecurityException, IOException {
        return new Mirrors(List.of(upstreams), TestUpstream::clientOf);
    }

    @Test
    void asksOnlyTheFirstThatAnswers() throws IOException, GeneralSecurityException {
        try (var first = TestUpstream.answering(ok("one"));
                var second = TestUpstream.answering(ok("two"));
                var mirrors = mirrors(mirrorAt(first, "/"), mirrorAt(second, "/"))) {
            assertEquals("200 one", mirrors.ask(READ));
            assertEquals(0, second.requests().size());
        }
    }

    @Test
    void tellsTheFirstFromTheOthers() throws IOException, GeneralSecurityException {
        final var first = new ArrayList<Boolean>();
        try (var server = TestUpstream.answering(ok("content"));
                var mirrors =
                        mirrors(mirrorAt(server, "/one/"), mirrorAt(server, "/two/"), mirrorAt(server, "/three/"))) {
            assertThrows(UpstreamUnavailableException.class, () -> mirrors.ask(mirror -> {
                first.add(mirror.first());
                throw new UpstreamUnavailableException("down");
            }));
        }
        assertEquals(List.of(true, false, false), first);
    }

    @Test
    void endsAtNotFound() throws IOException, GeneralSecurityException {
        try (var first = TestUpstream.answering(response(404, "", "Content-Length: 0"));
                var second = TestUpstream.answering(ok("two"));
                var mirrors = mirrors(mirrorAt(first, "/"), mirrorAt(second, "/"))) {
            assertEquals("404 ", mirrors.ask(READ));
            assertEquals(0, second.requests().size());
        }
    }

    @Test
    void endsAtBodyThatIsCutOff() throws IOException, GeneralSecurityException {
        try (var first = new TestUpstream((self, out) -> {
            TestUpstream.send(out, response(200, "abc", "Content-Length: 10"));
            out.close();
        });
                var second = TestUpstream.answering(ok("two"));
                var mirrors = mirrors(mirrorAt(first, "/"), mirrorAt(second, "/"))) {
            final var failure = assertThrows(IOException.class, () -> mirrors.ask(READ));

            assertFalse(failure instanceof UpstreamUnavailableException);
            assertEquals(0, second.requests().size());
        }
    }

    @Test
    void goesOnAfterErrorStatusAndRefusedConnection() throws IOException, GeneralSecurityException {
        final var gone = TestUpstream.answering(ok("gone"));
        gone.close();
        try (var busy = TestUpstream.answering(response(503, "", "Content-Length: 0"));
                var last = TestUpstream.answering(ok("three"));
                var mirrors = mirrors(mirrorAt(gone, "/"), mirrorAt(busy, "/"), mirrorAt(last, "/"))) {
            assertEquals("200 three", mirrors.ask(READ));
            assertEquals(1, busy.requests().size());
        }
    }

    @Test
    void namesEveryFailureWhenNoneIsLeft() throws IOException, GeneralSecurityException {
        try (var first = TestUpstream.answering(response(503, "", "Content-Length: 0"));
                var second = TestUpstream.answering(response(429, "", "Content-Length: 0"));
                var mirrors = mirrors(mirrorAt(first, "/"), mirrorAt(second, "/"))) {
            final var failure = assertThrows(UpstreamUnavailableException.class, () -> mirrors.ask(READ));

            final var one = "up.test:" + first.port() + ": status 503";
            final var two = "up.test:" + second.port() + ": status 429";
            assertEquals(one + "; " + two, failure.getMessage());
        }
    }

    @Test
    void sendsThePathAsItIsBelowTheUrl() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(ok("content"));
                var mirrors = mirrors(mirrorAt(server, "/base/"));
                var answer = mirrors.ask(mirror -> mirror.get("a:b/c+d@e", "text/plain", 100))) {
            assertEquals("content", text(answer));
            assertTrue(server.requests().getFirst().startsWith("GET /base/a:b/c+d@e HTTP/1.1\r\n"));
            assertTrue(server.requests().getFirst().contains("Accept: text/plain\r\n"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void fetchesLinkAtTheMirror(final boolean byOrigin) throws IOException, GeneralSecurityException {
        final var login = Optional.of(new Credentials("user", new Secret("password")));
        try (var server = TestUpstream.answering(ok("content"));
                // The link is outside the mirror's path, and is fetched all the same.
                var mirrors = mirrors(new Upstream(server.url("up.test", "/base/"), login, Set.of(),
                        TestUpstream.loopback(), List.of(TestUpstream.certificate())));
                var answer = mirrors
                        .ask(mirror -> mirror.get(server.url("up.test", "/elsewhere"), "text/plain", 100, byOrigin))) {
            assertEquals("content", text(answer));
            assertEquals(byOrigin, server.requests().getFirst().contains("Authorization: Basic "));
            assertTrue(server.requests().getFirst().startsWith("GET /elsewhere HTTP/1.1\r\n"));
            assertTrue(server.requests().getFirst().contains("Accept: text/plain\r\n"));
        }
    }

    @Test
    void refusesLinkAtAnotherHost() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(ok("content")); var mirrors = mirrors(mirrorAt(server, "/base/"))) {
            assertThrows(FetchDeniedException.class,
                    () -> mirrors.ask(mirror -> mirror.get(server.url("cdn.test", "/file"), "*/*", 100, true)));
            assertEquals(List.of(), server.requests());
        }
    }

    @Test
    void namesTheHost() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(ok("content")); var mirrors = mirrors(mirrorAt(server, "/base/"))) {
            assertEquals("up.test:" + server.port(), mirrors.ask(Mirrors.Mirror::host));
        }
    }

    /** Else a fallback added while the first mirror is down would hide what is cached. */
    @Test
    void keepsTheIdentityOfTheFirstWhenAnotherIsAdded() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(ok("content"));
                var one = mirrors(mirrorAt(server, "/one/"));
                var both = mirrors(mirrorAt(server, "/one/"), mirrorAt(server, "/two/"));
                var turned = mirrors(mirrorAt(server, "/two/"), mirrorAt(server, "/one/"))) {
            assertEquals(one.identity(), both.identity());
            assertNotEquals(one.identity(), turned.identity());
        }
    }

    @Test
    void reachesMirrorWithTheJvmsResolver() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(ok("content"));
                var mirrors = new Mirrors(List.of(TestUpstream.upstream(server.url("localhost", "/"))), IGNORE,
                        Duration.ofMinutes(1))) {
            assertEquals("200 content", mirrors.ask(READ));
        }
    }

    @Test
    void closesEveryClient() throws IOException, GeneralSecurityException {
        final var clients = new ArrayList<UpstreamClient>();
        try (var server = TestUpstream.answering(ok("content"))) {
            final var mirrors = new Mirrors(List.of(mirrorAt(server, "/one/"), mirrorAt(server, "/two/")), upstream -> {
                clients.add(TestUpstream.clientOf(upstream));
                return clients.getLast();
            });
            mirrors.close();

            assertEquals(2, clients.size());
            assertTrue(clients.stream().allMatch(client -> client.connections().isClosed()));
        }
    }

    @Test
    void closesTheFirstClientIfTheSecondCannotBeMade() throws IOException, GeneralSecurityException {
        final var clients = new ArrayList<UpstreamClient>();
        final var refusal = new GeneralSecurityException("no second client");
        try (var server = TestUpstream.answering(ok("content"))) {
            final var upstreams = List.of(mirrorAt(server, "/one/"), mirrorAt(server, "/two/"));

            final var failure = assertThrows(GeneralSecurityException.class, () -> new Mirrors(upstreams, upstream -> {
                if (!clients.isEmpty()) {
                    throw refusal;
                }
                clients.add(TestUpstream.clientOf(upstream));
                return clients.getFirst();
            }));

            assertSame(refusal, failure);
            assertTrue(clients.getFirst().connections().isClosed());
        }
    }

    @Test
    void closesTheRestAfterOneThatThrows() {
        final var closed = new ArrayList<String>();
        final var first = new IOException("first");
        final var second = new IOException("second");
        final Closeable one = () -> {
            closed.add("one");
            throw first;
        };
        final Closeable two = () -> {
            closed.add("two");
            throw second;
        };
        final Closeable three = () -> closed.add("three");

        final var failure =
                assertThrows(IOException.class, () -> Mirrors.closeAll(List.of(one, two, three).iterator()));

        // In reverse order, the later failure with the earlier one suppressed.
        assertEquals(List.of("three", "two", "one"), closed);
        assertSame(second, failure);
        assertArrayEquals(new Throwable[] { first }, failure.getSuppressed());
    }
}
