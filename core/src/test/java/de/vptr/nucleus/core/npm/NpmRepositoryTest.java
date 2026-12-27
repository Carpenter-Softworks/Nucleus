package de.vptr.nucleus.core.npm;

import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.requested;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.upstream.BrokenBodyException;
import de.vptr.nucleus.core.upstream.FetchDeniedException;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NpmRepositoryTest {

    static final NpmFile.Tarball TARBALL = new NpmFile.Tarball("pkg", "1.0.0");
    static final NpmFile.Metadata FULL = new NpmFile.Metadata("pkg", false);
    static final String CONTENT = "the content of a tarball";
    static final String PUBLIC_URL = "https://nucleus.example/npm/";
    /** Paths at the mirror {@code /}: the document of the version, that of the package, and the tarball. */
    static final String SINGLE = "/pkg/1.0.0";
    static final String LISTING = "/pkg";
    static final String FILE = "/files/pkg-1.0.0.tgz";
    static final Freshness FRESHNESS = new Freshness(Duration.ofMinutes(5), Duration.ofMinutes(1), false);
    private static final String TYPE = "application/octet-stream";

    private static byte[] hash(final String algorithm) throws NoSuchAlgorithmException {
        return MessageDigest.getInstance(algorithm).digest(CONTENT.getBytes(StandardCharsets.US_ASCII));
    }

    static String hex(final String algorithm) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(hash(algorithm));
    }

    static String sri(final String algorithm) throws NoSuchAlgorithmException {
        return algorithm.replace("-", "").toLowerCase(Locale.ROOT) + "-"
                + Base64.getEncoder().encodeToString(hash(algorithm));
    }

    /** A repository whose mirrors are these paths of the server, {@code /} if none is named. */
    static NpmRepository repository(final TestUpstream server, final long largestFile, final String... roots)
            throws GeneralSecurityException, IOException {
        final var paths = roots.length == 0 ? List.of("/") : List.of(roots);
        final var mirrors = paths.stream().map(root -> TestUpstream.upstream(server.url("localhost", root))).toList();
        return new NpmRepository(new Repository("npm", Format.NPM, URI.create(PUBLIC_URL), Set.of(Repository.ANONYMOUS),
                mirrors, Optional.empty(), FRESHNESS, Set.of()), largestFile, (host, cause) -> {
                }, Duration.ofMinutes(1));
    }

    static NpmRepository repository(final TestUpstream server) throws GeneralSecurityException, IOException {
        return repository(server, 10_000);
    }

    /** The {@code dist} of a version: its link, if any, and these members. */
    static String dist(final TestUpstream server, final String link, final String... members) {
        final var all = Stream.concat(
                link.isEmpty() ? Stream.of() : Stream.of("\"tarball\":\"" + server.url("localhost", link) + "\""),
                Stream.of(members));
        return "{" + String.join(",", all.toList()) + "}";
    }

    static String member(final String name, final String value) {
        return "\"" + name + "\":\"" + value + "\"";
    }

    static String single(final String dist) {
        return "{\"version\":\"1.0.0\",\"dist\":" + dist + "}";
    }

    static String listing(final String dist) {
        return "{\"versions\":{\"1.0.0\":{\"dist\":" + dist + "}}}";
    }

    /** The {@code dist} of a right tarball at {@link #FILE}. */
    static String right(final TestUpstream server) throws NoSuchAlgorithmException {
        return dist(server, FILE, member("integrity", sri("SHA-512")));
    }

    private static List<String> paths(final TestUpstream server) {
        return server.requests().stream().map(TestUpstream::requested).toList();
    }

    private static String text(final UpstreamResponse response) throws IOException {
        return new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static <T extends IOException> T assertFails(final Class<T> type, final String message,
            final TestUpstream server, final NpmRepository repository, final NpmFile file) {
        final var failure = assertThrows(type, () -> repository.source(file).fetch());
        assertEquals("localhost:" + server.port() + message, failure.getMessage());
        return failure;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = { "pkg | false | /pkg | application/json",
                    "pkg | true | /pkg | application/vnd.npm.install-v1+json; q=1.0, application/json; q=0.8, */*",
                    "@scope/pkg | false | /@scope%2fpkg | application/json" })
    void asksForTheDocumentOfTheRepresentation(final String name, final boolean abbreviated, final String path,
            final String accept) throws Exception {
        try (var server = serving(Map.of(path, file("{}", "Content-Type: application/x-other")));
                var repository = repository(server);
                var response = repository.source(new NpmFile.Metadata(name, abbreviated)).fetch()) {
            // Whatever the upstream sends is what is passed on, also the representation that was not asked for.
            assertEquals(Optional.of("application/x-other"), response.contentType());
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals(Set.of(), response.advertised());
            assertEquals("{}", text(response));
            assertEquals(List.of(path), paths(server));
            assertTrue(server.requests().getFirst().contains("Accept: " + accept + "\r\n"));
        }
    }

    @Test
    void rewritesTheLinksBelowThePublicUrl() throws Exception {
        final var document = "{\"versions\":{\"1.0.0\":{\"dist\":{\"tarball\":\"https://elsewhere/a.tgz\"}}}}";
        try (var server = serving(Map.of("/@scope%2fpkg", file(document)));
                var repository = repository(server);
                var response = repository.source(new NpmFile.Metadata("@scope/pkg", true)).fetch()) {
            assertEquals(document.replace("https://elsewhere/a.tgz", PUBLIC_URL + "@scope/pkg/-/pkg-1.0.0.tgz"),
                    text(response));
        }
    }

    @Test
    void failsAtVersionKeyOutsideTheGrammar() throws Exception {
        final var document = "{\"versions\":{\"secret-key\":{\"dist\":{\"tarball\":\"x\"}}}}";
        try (var server = serving(Map.of(LISTING, file(document)));
                var repository = repository(server);
                var response = repository.source(FULL).fetch()) {
            final var failure = assertThrows(IOException.class, () -> response.body().readAllBytes());

            assertEquals("localhost:" + server.port() + ": a version outside the grammar", failure.getMessage());
        }
    }

    @ParameterizedTest
    @CsvSource({ "404, false", "410, false", "404, true", "410, true" })
    void findsNoDocumentAtEitherMirror(final int status, final boolean later) throws Exception {
        try (var server =
                serving(Map.of("/one" + LISTING, status(later ? 503 : status), "/two" + LISTING, status(status)));
                var repository = repository(server, 1000, "/one/", "/two/")) {
            final var failure = assertFails(FillException.class, ": status " + status, server, repository, FULL);

            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            assertEquals(later ? List.of("/one" + LISTING, "/two" + LISTING) : List.of("/one" + LISTING),
                    paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 403, 500 })
    void failsAtAnotherStatus(final int status) throws Exception {
        try (var server = serving(Map.of(LISTING, status(status))); var repository = repository(server)) {
            final var failure = assertThrows(IOException.class, () -> repository.source(FULL).fetch());

            assertEquals("localhost:" + server.port() + ": status " + status, failure.getMessage());
            assertEquals(status == 500, failure instanceof UpstreamUnavailableException);

            assertEquals(1, server.requests().size());
        }
    }

    @Test
    void failsAtCompressedDocument() throws Exception {
        try (var server = serving(Map.of(LISTING, file("{}", "Content-Encoding: gzip")));
                var repository = repository(server)) {
            assertFails(IOException.class, ": status 200 with a Content-Encoding, although none was asked for", server,
                    repository, FULL);
        }
    }

    @Test
    void takesTheDocumentFromTheNextMirrorIfTheFirstIsUnavailable() throws Exception {
        try (var server = serving(Map.of("/one" + LISTING, status(503), "/two" + LISTING, file("{}")));
                var repository = repository(server, 1000, "/one/", "/two/");
                var response = repository.source(FULL).fetch()) {
            assertEquals("{}", text(response));
            assertEquals(List.of("/one" + LISTING, "/two" + LISTING), paths(server));
        }
    }

    @Test
    void takesTheTarballFromWhereTheDocumentOfItsVersionSays() throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(SINGLE, file(single(right(server))));
            files.put(FILE, file(CONTENT, "Content-Type: " + TYPE));

            try (var response = repository.source(TARBALL).fetch()) {
                assertEquals(Set.of(Digest.ofBytes(DigestAlgorithm.SHA512, hash("SHA-512"))), response.advertised());
                assertEquals(OptionalLong.of(CONTENT.length()), response.length());
                assertEquals(Optional.of(TYPE), response.contentType());
                assertEquals(CONTENT, text(response));
            }
            assertEquals(List.of(SINGLE, FILE), paths(server));
            assertTrue(server.requests().getFirst().contains("Accept: application/json\r\n"));
            assertTrue(server.requests().getLast().contains("Accept: */*\r\n"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "404", "403", "another version", "compressed", "no dist" })
    void asksForThePackageIfTheDocumentOfTheVersionCannotTell(final String why) throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            final var document = single(right(server));
            files.put(SINGLE, switch (why) {
                case "404", "403" -> status(Integer.parseInt(why));
                case "another version" -> file(document.replace("\"1.0.0\"", "\"1.0.1\""));
                case "compressed" -> file(document, "Content-Encoding: gzip");
                default -> file("{\"version\":\"1.0.0\"}");
            });
            files.put(LISTING, file(listing(right(server))));
            files.put(FILE, file(CONTENT));

            try (var response = repository.source(TARBALL).fetch()) {
                assertEquals(CONTENT, text(response));
            }
            assertEquals(List.of(SINGLE, LISTING, FILE), paths(server));
            assertTrue(server.requests().get(1).contains("Accept: " + TARBALL.listing().accept() + "\r\n"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 429, 500, 503 })
    void asksAnUnavailableMirrorNothingMore(final int status) throws Exception {
        try (var server = serving(Map.of(SINGLE, status(status), LISTING, file("{\"versions\":{}}")));
                var repository = repository(server)) {
            assertFails(UpstreamUnavailableException.class, ": status " + status, server, repository, TARBALL);

            assertEquals(List.of(SINGLE), paths(server));
        }
    }

    /** At the first mirror or a later one, which {@code NpmFillTest} tells apart. */
    @Test
    void findsNoTarballOfVersionThatThePackageDoesNotList() throws Exception {
        try (var server = serving(Map.of(LISTING, file("{\"versions\":{}}"))); var repository = repository(server)) {
            final var failure = assertFails(FillException.class, ": no such version", server, repository, TARBALL);

            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            assertEquals(List.of(SINGLE, LISTING), paths(server));
        }
    }

    @Test
    void findsNoTarballOfPackageThatDoesNotExist() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var failure = assertFails(FillException.class, ": status 404", server, repository, TARBALL);

            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
        }
    }

    @Test
    void failsAtDocumentThatIsNoJson() throws Exception {
        try (var server = serving(Map.of(SINGLE, file("{<"), LISTING, file("{}")));
                var repository = repository(server)) {
            assertThrows(IOException.class, () -> repository.source(TARBALL).fetch());

            assertEquals(List.of(SINGLE), paths(server));
        }
    }

    @Test
    void passesBrokenDocumentOnWithoutAskingFurther() throws Exception {
        try (var server = TestUpstream.byHead((head, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "{", "Content-Length: 40"));
            out.close();
        }); var repository = repository(server)) {
            assertThrows(BrokenBodyException.class, () -> repository.source(TARBALL).fetch());

            assertEquals(1, server.requests().size());
        }
    }

    /**
     * A document is read through a parser: that of a version inside the fetch of its tarball, that of a package while
     * its rewritten body is read. An interrupt has to end either as itself, since a broken body would let a stale copy
     * stand in.
     */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void interruptWhileReadingDocumentEndsTheRequest(final boolean tarball) throws Exception {
        final var sent = new CountDownLatch(1);
        try (var server = TestUpstream.byHead((head, out) -> {
            // The start of a document and no more. The server goes on to read from the connection, and so sees the
            // client close it.
            TestUpstream.send(out, TestUpstream.response(200, "{\"name\":\"pkg\",", "Content-Length: 40"));
            sent.countDown();
        }); var repository = repository(server)) {
            final var fetched = new CountDownLatch(1);
            final var failure = new CompletableFuture<Exception>();
            final var interrupted = new AtomicBoolean();
            final var thread = Thread.ofVirtual().start(() -> {
                final var thrown = assertThrows(Exception.class, () -> {
                    try (var response = repository.source(tarball ? TARBALL : FULL).fetch()) {
                        fetched.countDown();
                        response.body().readAllBytes();
                    }
                });
                interrupted.set(Thread.currentThread().isInterrupted());
                failure.complete(thrown);
            });

            assertTrue((tarball ? sent : fetched).await(10, TimeUnit.SECONDS));
            // The reader of the tarball's document has to be at it: until then the interrupt could end the wait for the
            // head, which is the client's own to end. The timeout of the class ends a wait for a reader that never is.
            while (tarball && thread.isAlive() && Stream.of(thread.getStackTrace())
                    .noneMatch(frame -> Dist.class.getName().equals(frame.getClassName()))) {
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(1));
            }
            thread.interrupt();

            // The client's own limits for a read are 30 s and more, so none of them is what ends it.
            final var thrown = failure.get(5, TimeUnit.SECONDS);
            assertEquals(InterruptedIOException.class, thrown.getClass(), thrown.toString());
            assertTrue(interrupted.get());
            // The fetch of a tarball never got past the document.
            assertEquals(tarball ? 1 : 0, fetched.getCount());
            assertTimeoutPreemptively(Duration.ofSeconds(5), server::awaitClosed);
            assertEquals(List.of(tarball ? SINGLE : LISTING), paths(server));
        }
    }

    /** The digests that the tarball is advertised with, for these members of its {@code dist}. */
    private static Set<Digest> advertised(final String... members) throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(SINGLE, file(single(dist(server, FILE, members))));
            files.put(FILE, file(CONTENT));
            try (var response = repository.source(TARBALL).fetch()) {
                return response.advertised();
            }
        }
    }

    @Test
    void advertisesWhatIntegrityNames() throws Exception {
        final var sha512 = Digest.ofBytes(DigestAlgorithm.SHA512, hash("SHA-512"));
        final var zero = new byte[64];

        assertEquals(Set.of(sha512, Digest.ofBytes(DigestAlgorithm.SHA512, zero)),
                advertised(member("integrity", sri("SHA-512") + " sha512-" + Base64.getEncoder().encodeToString(zero)),
                        member("shasum", hex("SHA-1"))));
    }

    @Test
    void advertisesTheShasumIfIntegrityNamesNothingKnown() throws Exception {
        final var sha1 = Set.of(new Digest(DigestAlgorithm.SHA1, hex("SHA-1")));

        assertEquals(sha1, advertised(member("integrity", "whirlpool-AAAA"), member("shasum", hex("SHA-1"))));
        assertEquals(sha1, advertised(member("shasum", hex("SHA-1"))));
        assertEquals(Set.of(), advertised());
        assertEquals(Set.of(), advertised(member("integrity", "whirlpool-AAAA")));
    }

    @ParameterizedTest
    @CsvSource({ "integrity, sha512-c2VjcmV0", "shasum, secret" })
    void refusesUnreadableDigestBeforeTheDownload(final String name, final String value) throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(SINGLE, file(single(dist(server, FILE, member(name, value)))));

            assertFails(UntrustedContentException.class, ": an unreadable digest", server, repository, TARBALL);

            assertEquals(List.of(SINGLE), paths(server));
        }
    }

    @Test
    void refusesLinkAtAnotherHost() throws Exception {
        final var document = single("{\"tarball\":\"https://elsewhere.example/pkg-1.0.0.tgz\"}");
        try (var server = serving(Map.of(SINGLE, file(document))); var repository = repository(server)) {
            assertThrows(FetchDeniedException.class, () -> repository.source(TARBALL).fetch());

            assertEquals(List.of(SINGLE), paths(server));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = { "{} | : no link to the tarball",
            "{\"tarball\":\"https://secret %\"} | : an unreadable link to the tarball" })
    void failsWithoutReadableLink(final String dist, final String message) throws Exception {
        try (var server = serving(Map.of(SINGLE, file(single(dist)))); var repository = repository(server)) {
            assertFails(IOException.class, message, server, repository, TARBALL);

            assertEquals(List.of(SINGLE), paths(server));
        }
    }

    @ParameterizedTest
    @CsvSource({ "404, : status 404", "500, : status 500" })
    void failsIfTheTarballCannotBeFetched(final int status, final String message) throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(SINGLE, file(single(right(server))));
            files.put(FILE, status(status));

            final var failure = assertFails(IOException.class, message, server, repository, TARBALL);

            assertEquals(status == 404, failure instanceof FillException);
            assertEquals(status == 500, failure instanceof UpstreamUnavailableException);
        }
    }

    @Test
    void refusesTarballLargerThanAllowed() throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server, 1000)) {
            files.put(SINGLE, file(single(right(server))));
            files.put(FILE, file("x".repeat(1001)));

            assertFails(IOException.class, ": a body larger than allowed", server, repository, TARBALL);
        }
    }

    /** Where the upstream's login goes with the link that a document names. */
    @Nested
    class Login {

        /** The other host is allowed, and the link that it or the origin names is at the origin. */
        @ParameterizedTest
        @CsvSource({ "version, true", "listing, true", "version, false", "listing, false" })
        void goesWithTheLinkOnlyIfTheOriginNamedIt(final String kind, final boolean redirected) throws Exception {
            final var files = new ConcurrentHashMap<String, String>();
            final var elsewhere = new ConcurrentHashMap<String, String>();
            try (var other = serving(elsewhere);
                    var origin = serving(files);
                    var repository = loggingIn(origin, "/", Set.of(), Set.of("localhost:" + other.port()))) {
                final var path = "version".equals(kind) ? SINGLE : LISTING;
                final var document = file("version".equals(kind) ? single(right(origin)) : listing(right(origin)));
                if (redirected) {
                    files.put(path, TestUpstream.response(302, "", "Location: " + other.url("localhost", path),
                            "Content-Length: 0"));
                    elsewhere.put(path, document);
                } else {
                    files.put(path, document);
                }
                files.put(FILE, file(CONTENT));

                try (var response = repository.source(TARBALL).fetch()) {
                    assertEquals(CONTENT, text(response));
                }

                assertEquals(FILE, requested(origin.requests().getLast()));
                assertEquals(!redirected, origin.requests().getLast().contains("Authorization:"));
                assertTrue(origin.requests().getFirst().contains("Authorization:"));
                assertEquals(redirected ? 1 : 0, other.requests().size());
                assertTrue(other.requests().stream().noneMatch(head -> head.contains("Authorization:")));
            }
        }

        /** The upstream is at {@code /registry/}, the tarball that its document names at {@link #FILE}. */
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void goesWithLinkOutsideTheUrlsPathOnlyIfItsPathIsListed(final boolean listed) throws Exception {
            final var files = new ConcurrentHashMap<String, String>();
            try (var origin = serving(files);
                    var repository = loggingIn(origin, "/registry/", listed ? Set.of("/files/") : Set.of(), Set.of())) {
                files.put("/registry" + SINGLE, file(single(right(origin))));
                files.put(FILE, file(CONTENT));

                try (var response = repository.source(TARBALL).fetch()) {
                    assertEquals(CONTENT, text(response));
                }

                assertEquals(FILE, requested(origin.requests().getLast()));
                assertEquals(listed, origin.requests().getLast().contains("Authorization:"));
                assertTrue(origin.requests().getFirst().contains("Authorization:"));
            }
        }

        private static NpmRepository loggingIn(final TestUpstream origin, final String path,
                final Set<String> credentialPaths, final Set<String> allowedHosts)
                throws GeneralSecurityException, IOException {
            final var plain = TestUpstream.upstream(origin.url("localhost", path));
            final var upstream = new Upstream(plain.url(), Optional.of(new Credentials("user", new Secret("password"))),
                    credentialPaths, allowedHosts, plain.privateAddresses(), plain.authorities());
            return new NpmRepository(new Repository("npm", Format.NPM, URI.create(PUBLIC_URL),
                    Set.of(Repository.ANONYMOUS), List.of(upstream), Optional.empty(), FRESHNESS, Set.of()), 10_000,
                    (host, cause) -> {
                    }, Duration.ofMinutes(1));
        }
    }

    /** The limit on a document, as the upstream sends it and as nucleus gives it out. */
    @Nested
    class LargestDocument {

        @Test
        void failsAtDocumentThatGrowsBeyondTheLargestFileAsRewritten() throws Exception {
            final var document = listing("{\"tarball\":0}");
            try (var server = serving(Map.of(LISTING, file(document)));
                    var repository = repository(server, document.length() + 10);
                    var response = repository.source(FULL).fetch()) {
                final var failure = assertThrows(IOException.class, () -> response.body().readAllBytes());

                assertEquals("The rewritten document is larger than allowed", failure.getMessage());
            }
        }

        /**
         * The package's document, that of one version, and that of the package when the version's is not there. A
         * length that is declared is refused before the body is read, a chunked body while it is.
         */
        @ParameterizedTest
        @CsvSource({ "document, false", "document, true", "version, false", "version, true", "listing, false",
                "listing, true" })
        void refusesDocumentLargerThanAllowed(final String kind, final boolean chunked) throws Exception {
            final var files = new ConcurrentHashMap<String, String>();
            try (var server = serving(files); var repository = repository(server, 1000)) {
                final var document = "version".equals(kind) ? single(right(server)) : listing(right(server));
                // Right in all but its size, so that only the limit refuses it.
                final var large =
                        document.substring(0, document.length() - 1) + ",\"readme\":\"" + "x".repeat(1000) + "\"}";
                files.put("version".equals(kind) ? SINGLE : LISTING,
                        chunked ? TestUpstream.response(200,
                                Integer.toHexString(large.length()) + "\r\n" + large + "\r\n0\r\n\r\n",
                                "Transfer-Encoding: chunked") : file(large));
                files.put(FILE, file(CONTENT));
                final var wanted = "document".equals(kind) ? FULL : TARBALL;

                final var failure = assertThrows(IOException.class, () -> {
                    try (var response = repository.source(wanted).fetch()) {
                        response.body().readAllBytes();
                    }
                });

                assertEquals("localhost:" + server.port() + ": a body larger than allowed", failure.getMessage());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { SINGLE, FILE })
    void takesEverythingFromTheNextMirrorIfTheFirstIsUnavailable(final String unavailable) throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server, 1000, "/one/", "/two/")) {
            final var first = dist(server, "/one" + FILE, member("shasum", hex("SHA-1")));
            files.put("/one" + SINGLE, SINGLE.equals(unavailable) ? status(503) : file(single(first)));
            // Never asked for: an unavailable mirror is left at once.
            files.put("/one" + LISTING, file(listing(first)));
            files.put("/one" + FILE, status(503));
            files.put("/two" + SINGLE, file(single(dist(server, "/two" + FILE))));
            files.put("/two" + FILE, file(CONTENT));

            try (var response = repository.source(TARBALL).fetch()) {
                assertEquals(Set.of(), response.advertised());
                assertEquals(CONTENT, text(response));
            }
            assertEquals(SINGLE.equals(unavailable) ? List.of("/one" + SINGLE, "/two" + SINGLE, "/two" + FILE)
                    : List.of("/one" + SINGLE, "/one" + FILE, "/two" + SINGLE, "/two" + FILE), paths(server));
        }
    }

    /**
     * The body of the answer never ends, so that the server only gets past it once the connection is gone. It is
     * refused: compressed, or no JSON.
     */
    @ParameterizedTest
    @CsvSource({ "document, /pkg, gzip, Content-Encoding", "version, /pkg/1.0.0, gzip, status 404",
            "version, /pkg/1.0.0, identity, JsonParseException", "listing, /pkg, gzip, Content-Encoding",
            "listing, /pkg, identity, JsonParseException", "tarball, /files/pkg-1.0.0.tgz, gzip, Content-Encoding" })
    void closesTheAnswerThatItRefuses(final String kind, final String trickled, final String encoding,
            final String reason) throws Exception {
        final var gone = new CountDownLatch(1);
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = TestUpstream.byHead((head, out) -> {
            if (requested(head).equals(trickled)) {
                try {
                    TestUpstream.trickle(out,
                            TestUpstream.response(200, "", "Content-Length: 1000", "Content-Encoding: " + encoding),
                            "<", Duration.ofMillis(50));
                } finally {
                    gone.countDown();
                }
            }
            TestUpstream.send(out, files.getOrDefault(requested(head), status(404)));
        }); var repository = repository(server)) {
            if ("tarball".equals(kind)) {
                files.put(SINGLE, file(single(right(server))));
            }

            // A compressed document of the version is passed over, and the package's is not there.
            final var refusal = assertThrows(IOException.class,
                    () -> repository.source("document".equals(kind) ? FULL : TARBALL).fetch());

            // Of what is no JSON only the parser's exception is pinned, by its class: its message can quote the
            // document.
            assertTrue(refusal.toString().contains(reason), refusal.getClass().getName());

            assertTrue(gone.await(10, TimeUnit.SECONDS), "the connection is still open");
        }
    }

    @Test
    void cachesUnderTheFilesPathWithWhatItNeeds() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var document = repository.resource(FULL);
            final var tarball = repository.resource(TARBALL);

            assertEquals("npm", document.key().repository());
            assertTrue(document.key().upstream().startsWith("localhost:" + server.port() + "#"));
            assertEquals("pkg/-/full", document.key().path());
            assertEquals(Optional.of(FRESHNESS), document.freshness());
            assertEquals(Verification.UNVERIFIED, document.minimum());
            assertEquals("pkg/1.0.0", tarball.key().path());
            assertFalse(document.immutable());
            assertTrue(tarball.immutable());
            assertEquals(Verification.CORRUPTION_CHECKED, tarball.minimum());
        }
    }

    @Test
    void asksNothingOnceClosed() throws Exception {
        try (var server = serving(Map.of())) {
            final var repository = repository(server);
            repository.close();

            assertThrows(IOException.class, () -> repository.source(TARBALL).fetch());

            assertEquals(List.of(), server.requests());
        }
    }
}
