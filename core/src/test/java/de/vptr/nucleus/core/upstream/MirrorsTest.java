package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.TestUpstream.IGNORE;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.response;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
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
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.RefusedContentException;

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
        return mirrors(InstantSource.system(), upstreams);
    }

    private static Mirrors mirrors(final InstantSource clock, final Upstream... upstreams)
            throws GeneralSecurityException, IOException {
        return new Mirrors(List.of(upstreams), TestUpstream::clientOf, clock);
    }

    @Test
    void asksOnlyTheFirstThatAnswers() throws IOException, GeneralSecurityException {
        try (var first = TestUpstream.answering(file("one"));
                var second = TestUpstream.answering(file("two"));
                var mirrors = mirrors(mirrorAt(first, "/"), mirrorAt(second, "/"))) {
            assertEquals("200 one", mirrors.ask(READ));
            assertEquals(0, second.requests().size());
        }
    }

    @Test
    void tellsTheFirstFromTheOthers() throws IOException, GeneralSecurityException {
        final var first = new ArrayList<Boolean>();
        try (var server = TestUpstream.answering(file("content"));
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
                var second = TestUpstream.answering(file("two"));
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
                var second = TestUpstream.answering(file("two"));
                var mirrors = mirrors(mirrorAt(first, "/"), mirrorAt(second, "/"))) {
            final var failure = assertThrows(IOException.class, () -> mirrors.ask(READ));

            assertFalse(failure instanceof UpstreamUnavailableException);
            assertEquals(0, second.requests().size());
        }
    }

    @Test
    void goesOnAfterErrorStatusAndRefusedConnection() throws IOException, GeneralSecurityException {
        final var gone = TestUpstream.answering(file("gone"));
        try (var busy = TestUpstream.answering(response(503, "", "Content-Length: 0"));
                var last = TestUpstream.answering(file("three"));
                var mirrors = mirrors(mirrorAt(gone, "/"), mirrorAt(busy, "/"), mirrorAt(last, "/"))) {
            // Not before: one of the others could get its port.
            gone.close();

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
    void recordsWhatEachMirrorLastDid() throws IOException, GeneralSecurityException {
        final var at = Instant.parse("2026-01-02T03:04:05Z");
        final var gone = TestUpstream.answering(file("gone"));
        try (var busy = TestUpstream.answering(status(503));
                var missing = TestUpstream.answering(status(404));
                var unasked = TestUpstream.answering(file("unasked"));
                var mirrors = mirrors(InstantSource.fixed(at), mirrorAt(gone, "/"), mirrorAt(busy, "/"),
                        mirrorAt(missing, "/"), mirrorAt(unasked, "/"))) {
            // Not before: one of the others could get its port.
            gone.close();

            assertEquals("404 ", mirrors.ask(READ));

            final var refused = "up.test:" + gone.port() + ": HttpHostConnectException";
            final var status = "up.test:" + busy.port() + ": status 503";
            assertEquals(
                    List.of(new MirrorHealth("up.test:" + gone.port(), Optional.empty(),
                            Optional.of(new MirrorHealth.Failure(at, refused))),
                            new MirrorHealth("up.test:" + busy.port(), Optional.empty(),
                                    Optional.of(new MirrorHealth.Failure(at, status))),
                            new MirrorHealth("up.test:" + missing.port(), Optional.of(at), Optional.empty()),
                            new MirrorHealth("up.test:" + unasked.port(), Optional.empty(), Optional.empty())),
                    mirrors.health());
        }
    }

    /** By a link too. What the caller catches is what the client threw: it decides whether a stale copy stands in. */
    @Test
    void keepsTheLastFailureBesideTheLastAnswer() throws IOException, GeneralSecurityException {
        final var first = Instant.parse("2026-01-02T03:04:05Z");
        final var passed = new AtomicInteger();
        try (var server = TestUpstream.inTurn(file("one"), status(503), file("three"));
                var mirrors = mirrors(() -> first.plusSeconds(passed.get()), mirrorAt(server, "/"))) {
            final var link = server.url("up.test", "/a");
            final Mirrors.Question<String> follow = mirror -> {
                try (var answer = mirror.get(link, "*/*", 100, true)) {
                    return text(answer);
                }
            };
            final var host = "up.test:" + server.port();
            assertEquals("one", mirrors.ask(follow));

            passed.set(1);
            final var failure = assertThrows(UpstreamUnavailableException.class, () -> mirrors.ask(READ));
            assertEquals(host + ": status 503", failure.getMessage());
            final var failed = Optional.of(new MirrorHealth.Failure(first.plusSeconds(1), host + ": status 503"));
            assertEquals(List.of(new MirrorHealth(host, Optional.of(first), failed)), mirrors.health());

            passed.set(2);
            assertEquals("three", mirrors.ask(follow));
            assertEquals(List.of(new MirrorHealth(host, Optional.of(first.plusSeconds(2)), failed)), mirrors.health());
        }
    }

    /** One that lets no other mirror be asked. */
    @Test
    void recordsAnyOtherFailureToo() throws IOException, GeneralSecurityException {
        final var at = Instant.parse("2026-01-02T03:04:05Z");
        try (var server = TestUpstream.answering(file("content"));
                var mirrors = mirrors(InstantSource.fixed(at), mirrorAt(server, "/"))) {
            final var failure = assertThrows(IOException.class, () -> mirrors.ask(mirror -> mirror.get("a", "*/*", 1)));

            final var host = "up.test:" + server.port();
            final var reason = host + ": a body larger than allowed";
            assertEquals(RefusedContentException.class, failure.getClass());
            assertEquals(reason, failure.getMessage());
            assertEquals(List
                    .of(new MirrorHealth(host, Optional.empty(), Optional.of(new MirrorHealth.Failure(at, reason)))),
                    mirrors.health());
        }
    }

    @Test
    void sendsThePathAsItIsBelowTheUrl() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(file("content"));
                var mirrors = mirrors(mirrorAt(server, "/base/"));
                var answer = mirrors.ask(mirror -> mirror.get("a:b/c+d@e", "text/plain", 100))) {
            assertEquals("content", text(answer));
            assertTrue(server.requests().getFirst().startsWith("GET /base/a:b/c+d@e HTTP/1.1\r\n"));
            assertTrue(server.requests().getFirst().contains("Accept: text/plain\r\n"));
        }
    }

    /** A mirror at {@code /base/} with a login, which also goes below {@code /files/}. */
    private static Upstream withLogin(final TestUpstream server) {
        return withLogin(server, "/base/", "/files/");
    }

    private static Upstream withLogin(final TestUpstream server, final String path, final String also) {
        return new Upstream(server.url("up.test", path),
                Optional.of(new Credentials("user", new Secret("password"), false)), Set.of(also), Set.of(),
                TestUpstream.loopback(), List.of(TestUpstream.certificate()), "up.test:" + server.port());
    }

    /** Every link is fetched, with or without the login. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /base/pkg/-/pkg-1.0.0.tgz                        | true  | true
            /base/pkg/-/pkg-1.0.0.tgz                        | false | false
            /base/@scope%2fpkg/-/pkg-1.0.0.tgz               | true  | true
            /base/%40scope%2Fpkg/-/1.0.0/pkg-1.0.0.tgz       | true  | true
            /base/.hidden/..pkg/pkg.tgz                      | true  | true
            /base/pkg.tgz?next=/../                          | true  | true
            /files/7/pkg-1.0.0.tgz                           | true  | true
            /files/7/pkg-1.0.0.tgz                           | false | false
            /elsewhere/pkg.tgz                               | true  | false
            /basement/pkg.tgz                                | true  | false
            /base                                            | true  | false
            /BASE/pkg.tgz                                    | true  | false
            /base/../elsewhere/pkg.tgz                       | true  | false
            /base/%2e%2e/elsewhere/pkg.tgz                   | true  | false
            /base/..%2felsewhere/pkg.tgz                     | true  | false
            /base/..;/elsewhere/pkg.tgz                      | true  | false
            /base/..%3b/elsewhere/pkg.tgz                    | true  | false
            /base/./pkg.tgz                                  | true  | false
            /base/pkg/..                                     | true  | false
            /base/pkg/.                                      | true  | false
            /base/%252e%252e/elsewhere/pkg.tgz               | true  | false
            /base/%5c..%5celsewhere/pkg.tgz                  | true  | false
            /base/%c0%ae%c0%ae/elsewhere/pkg.tgz             | true  | false
            /base/%00/pkg.tgz                                | true  | false
            /base/a%20b.tgz                                  | true  | false
            /base/%C3%A9.tgz                                 | true  | false
            /base%2fpkg.tgz                                  | true  | false
            /files%2F7/pkg-1.0.0.tgz                         | true  | false
            /base/..%3felsewhere/pkg.tgz                     | true  | false
            /base/..%23elsewhere/pkg.tgz                     | true  | false
            /base/a%3fb.tgz                                  | true  | false
            """)
    void sendsTheLoginWithLinkOnlyBelowItsPaths(final String path, final boolean byOrigin, final boolean login)
            throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(file("content"));
                var mirrors = mirrors(withLogin(server));
                var answer =
                        mirrors.ask(mirror -> mirror.get(server.url("up.test", path), "text/plain", 100, byOrigin))) {
            assertEquals("content", text(answer));
            assertEquals(login, server.requests().getFirst().contains("Authorization: Basic "));
            assertTrue(server.requests().getFirst().startsWith("GET " + path + " HTTP/1.1\r\n"));
            assertTrue(server.requests().getFirst().contains("Accept: text/plain\r\n"));
        }
    }

    /** A later mirror goes by its own paths, not by those of the first. */
    @ParameterizedTest
    @CsvSource({ "/other/pkg.tgz, true", "/own/pkg.tgz, true", "/base/pkg.tgz, false", "/files/pkg.tgz, false" })
    void sendsTheLoginOfLaterMirrorOnlyBelowItsOwnPaths(final String path, final boolean login)
            throws IOException, GeneralSecurityException {
        try (var down = TestUpstream.answering(response(503, "", "Content-Length: 0"));
                var server = TestUpstream.answering(file("content"));
                var mirrors = mirrors(withLogin(down), withLogin(server, "/other/", "/own/"));
                var answer = mirrors.ask(mirror -> mirror.get((mirror.first() ? down : server).url("up.test", path),
                        "*/*", 100, true))) {
            assertEquals("content", text(answer));
            assertEquals(login, server.requests().getFirst().contains("Authorization: Basic "));
        }
    }

    @Test
    void refusesLinkWithoutPath() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(file("content")); var mirrors = mirrors(withLogin(server))) {
            assertThrows(FetchDeniedException.class,
                    () -> mirrors.ask(mirror -> mirror.get(URI.create("https:opaque"), "*/*", 100, true)));
            assertEquals(List.of(), server.requests());
        }
    }

    @Test
    void refusesLinkAtAnotherHost() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(file("content")); var mirrors = mirrors(mirrorAt(server, "/base/"))) {
            assertThrows(FetchDeniedException.class,
                    () -> mirrors.ask(mirror -> mirror.get(server.url("cdn.test", "/file"), "*/*", 100, true)));
            assertEquals(List.of(), server.requests());
        }
    }

    /** The refused link says something of the mirror that sent it, and its host can have any length. */
    @Test
    void recordsStartOfReasonForRefusedLink() throws IOException, GeneralSecurityException {
        final var link = URI.create("https://" + "a".repeat(600) + "/file");
        try (var server = TestUpstream.answering(file("content")); var mirrors = mirrors(mirrorAt(server, "/base/"))) {
            assertThrows(FetchDeniedException.class, () -> mirrors.ask(mirror -> mirror.get(link, "*/*", 100, true)));
            assertEquals("a".repeat(500), mirrors.health().getFirst().lastFailure().orElseThrow().reason());
        }
    }

    @Test
    void namesTheHost() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(file("content")); var mirrors = mirrors(mirrorAt(server, "/base/"))) {
            assertEquals("up.test:" + server.port(), mirrors.ask(Mirrors.Mirror::host));
        }
    }

    /** Else a fallback added while the first mirror is down would hide what is cached. */
    @Test
    void keepsTheIdentityOfTheFirstWhenAnotherIsAdded() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(file("content"));
                var one = mirrors(mirrorAt(server, "/one/"));
                var both = mirrors(mirrorAt(server, "/one/"), mirrorAt(server, "/two/"));
                var turned = mirrors(mirrorAt(server, "/two/"), mirrorAt(server, "/one/"))) {
            assertEquals(one.identity(), both.identity());
            assertNotEquals(one.identity(), turned.identity());
        }
    }

    @Test
    void reachesMirrorWithTheJvmsResolver() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(file("content"));
                var mirrors = new Mirrors(List.of(TestUpstream.upstream(server.url("localhost", "/"))), IGNORE,
                        Duration.ofMinutes(1))) {
            assertEquals("200 content", mirrors.ask(READ));
        }
    }

    @Test
    void closesEveryClient() throws IOException, GeneralSecurityException {
        final var clients = new ArrayList<UpstreamClient>();
        try (var server = TestUpstream.answering(file("content"))) {
            final var mirrors = new Mirrors(List.of(mirrorAt(server, "/one/"), mirrorAt(server, "/two/")), upstream -> {
                clients.add(TestUpstream.clientOf(upstream));
                return clients.getLast();
            }, InstantSource.system());
            mirrors.close();

            assertEquals(2, clients.size());
            assertTrue(clients.stream().allMatch(client -> client.connections().isClosed()));
        }
    }

    @Test
    void closesTheFirstClientIfTheSecondCannotBeMade() throws IOException, GeneralSecurityException {
        final var clients = new ArrayList<UpstreamClient>();
        final var refusal = new GeneralSecurityException("no second client");
        try (var server = TestUpstream.answering(file("content"))) {
            final var upstreams = List.of(mirrorAt(server, "/one/"), mirrorAt(server, "/two/"));

            final var failure = assertThrows(GeneralSecurityException.class, () -> new Mirrors(upstreams, upstream -> {
                if (!clients.isEmpty()) {
                    throw refusal;
                }
                clients.add(TestUpstream.clientOf(upstream));
                return clients.getFirst();
            }, InstantSource.system()));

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
