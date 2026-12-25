package de.vptr.nucleus.core.maven;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StoreLimits;
import de.vptr.nucleus.core.upstream.RefusalListener;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MavenRepositoryTest {

    private static final String JAR = "g/a/1/a-1.jar";
    private static final MavenFile ARTIFACT = new MavenFile(JAR);
    private static final String CONTENT = "the content of a jar";
    private static final String TYPE = "application/java-archive";
    private static final String NOT_FOUND = status(404);
    private static final int SIDECAR = 64 * 1024;
    /** For content that can change, which this format does not serve. */
    private static final Freshness FRESHNESS = new Freshness(Duration.ZERO, Duration.ZERO, false);

    private static String status(final int status) {
        return TestUpstream.response(status, "", "Content-Length: 0");
    }

    private static String file(final String body, final String... more) {
        final var headers = Stream.concat(Stream.of("Content-Length: " + body.length()), Stream.of(more));
        return TestUpstream.response(200, body, headers.toArray(String[]::new));
    }

    private static String hex(final String algorithm) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance(algorithm).digest(CONTENT.getBytes(StandardCharsets.US_ASCII)));
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String requested(final String head) {
        return head.split(" ", -1)[1];
    }

    /** The port that the request names in its {@code Host} header. */
    private static String port(final String head) {
        return head.split("Host: localhost:", -1)[1].split("\r\n", -1)[0];
    }

    /** A server that answers each path with what is given for it, and every other with a 404. */
    private static TestUpstream serving(final Map<String, String> answers) throws IOException {
        return TestUpstream
                .byHead((head, out) -> TestUpstream.send(out, answers.getOrDefault(requested(head), NOT_FOUND)));
    }

    /** What was asked for, in order. SHA-512 and SHA-256 are asked for at once, and always listed in that order. */
    private static List<String> paths(final TestUpstream server) {
        final var paths = new ArrayList<>(server.requests().stream().map(MavenRepositoryTest::requested).toList());
        for (var i = 1; i < paths.size(); i++) {
            if (paths.get(i - 1).endsWith(".sha256") && paths.get(i).endsWith(".sha512")) {
                Collections.swap(paths, i - 1, i);
            }
        }
        return paths;
    }

    /** A repository whose mirrors are these paths of the server, {@code /} if none is named. */
    private static MavenRepository repository(final TestUpstream server, final long largestFile, final String... roots)
            throws GeneralSecurityException, IOException {
        final var mirrors = Stream.of(roots.length == 0 ? new String[] { "/" } : roots)
                .map(root -> TestUpstream.upstream(server.url("localhost", root))).toList();
        return repository(mirrors, largestFile, (host, cause) -> {
        });
    }

    private static MavenRepository repository(final List<Upstream> mirrors, final long largestFile,
            final RefusalListener listener) throws GeneralSecurityException, IOException {
        return new MavenRepository(
                new Repository("releases", Format.MAVEN, URI.create("https://nucleus.example/maven/"),
                        Set.of(Repository.ANONYMOUS), mirrors, Optional.empty(), FRESHNESS, Set.of()),
                largestFile, listener, Duration.ofMinutes(1));
    }

    private static MavenRepository repository(final TestUpstream server) throws GeneralSecurityException, IOException {
        return repository(server, 1000);
    }

    private static String text(final UpstreamResponse response) throws IOException {
        return new String(response.body().readAllBytes(), StandardCharsets.ISO_8859_1);
    }

    private static <T extends IOException> T assertFails(final Class<T> type, final String message,
            final TestUpstream server, final MavenRepository repository, final MavenFile file) {
        final var failure = assertThrows(type, () -> repository.source(file).fetch());
        assertEquals("localhost:" + server.port() + message, failure.getMessage());
        return failure;
    }

    @Test
    void asksForTheStrongestChecksumLikeMavenCentralHasIt() throws Exception {
        try (var server = serving(Map.of("/" + JAR, file(CONTENT, "Content-Type: " + TYPE), "/" + JAR + ".sha1",
                file(hex("SHA-1") + "\n"), "/" + JAR + ".md5", file(hex("MD5"))));
                var repository = repository(server);
                var response = repository.source(ARTIFACT).fetch()) {
            assertEquals(Set.of(new Digest(DigestAlgorithm.SHA1, hex("SHA-1"))), response.advertised());
            assertEquals(OptionalLong.of(CONTENT.length()), response.length());
            assertEquals(Optional.of(TYPE), response.contentType());
            assertEquals(CONTENT, text(response));
            assertEquals(List.of("/" + JAR, "/" + JAR + ".sha512", "/" + JAR + ".sha256", "/" + JAR + ".sha1"),
                    paths(server));
            assertTrue(server.requests().stream().allMatch(head -> head.contains("Accept: */*\r\n")));
        }
    }

    /** What comes of SHA-256 does not matter then, but if it is there it counts too. */
    @ParameterizedTest
    @ValueSource(ints = { 200, 404, 503 })
    void stopsAtSha512(final int sha256) throws Exception {
        final var strongest = new Digest(DigestAlgorithm.SHA512, hex("SHA-512"));
        final var other = sha256 == 200 ? file(hex("SHA-256")) : status(sha256);
        try (var server = serving(Map.of("/" + JAR, file(CONTENT), "/" + JAR + ".sha512", file(strongest.hex()),
                "/" + JAR + ".sha256", other));
                var repository = repository(server);
                var response = repository.source(ARTIFACT).fetch()) {
            assertEquals(sha256 == 200 ? Set.of(strongest, new Digest(DigestAlgorithm.SHA256, hex("SHA-256")))
                    : Set.of(strongest), response.advertised());
            assertEquals(CONTENT, text(response));
            assertEquals(List.of("/" + JAR, "/" + JAR + ".sha512", "/" + JAR + ".sha256"), paths(server));
        }
    }

    /** The server answers neither before it was asked for both. */
    @Test
    void asksForTheStrongChecksumsAtOnce() throws Exception {
        final var both = new CountDownLatch(2);
        try (var server = TestUpstream.byHead((head, out) -> {
            final var path = requested(head);
            if (path.endsWith(".sha512") || path.endsWith(".sha256")) {
                both.countDown();
                await(both);
            }
            TestUpstream.send(out,
                    path.endsWith(".sha512") ? NOT_FOUND : file(path.endsWith(".sha256") ? hex("SHA-256") : CONTENT));
        }); var repository = repository(server); var response = repository.source(ARTIFACT).fetch()) {
            assertEquals(Set.of(new Digest(DigestAlgorithm.SHA256, hex("SHA-256"))), response.advertised());
            assertEquals(CONTENT, text(response));
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest
    @CsvSource({ "200, <html></html>, identity", "200, '', identity", "200, checksum, gzip", "403, '', identity" })
    void passesOverChecksumFileThatCannotBeRead(final int status, final String body, final String encoding)
            throws Exception {
        final var sha256 = TestUpstream.response(status, body.replace("checksum", hex("SHA-256")),
                "Content-Length: " + body.replace("checksum", hex("SHA-256")).length(),
                "Content-Encoding: " + encoding);
        try (var server = serving(Map.of("/" + JAR, file(CONTENT), "/" + JAR + ".sha256", sha256, "/" + JAR + ".sha1",
                file(hex("SHA-1"), "Content-Encoding: Identity")));
                var repository = repository(server);
                var response = repository.source(ARTIFACT).fetch()) {
            assertEquals(Set.of(new Digest(DigestAlgorithm.SHA1, hex("SHA-1"))), response.advertised());
            assertEquals(List.of("/" + JAR, "/" + JAR + ".sha512", "/" + JAR + ".sha256", "/" + JAR + ".sha1"),
                    paths(server));
        }
    }

    @Test
    void advertisesNothingWithoutChecksumFile() throws Exception {
        try (var server = serving(Map.of("/" + JAR, file(CONTENT)));
                var repository = repository(server);
                var response = repository.source(ARTIFACT).fetch()) {
            assertEquals(Set.of(), response.advertised());
            assertEquals(List.of("/" + JAR, "/" + JAR + ".sha512", "/" + JAR + ".sha256", "/" + JAR + ".sha1",
                    "/" + JAR + ".md5"), paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { ".sha512", ".sha256" })
    void takesArtifactAndChecksumFromTheNextMirrorIfOneChecksumIsUnavailable(final String suffix) throws Exception {
        try (var server = serving(
                Map.of("/one/" + JAR, file(CONTENT), "/one/" + JAR + suffix, status(503), "/one/" + JAR + ".sha1",
                        file(hex("SHA-1")), "/two/" + JAR, file(CONTENT), "/two/" + JAR + ".sha1", file(hex("SHA-1"))));
                var repository = repository(server, 1000, "/one/", "/two/");
                var response = repository.source(ARTIFACT).fetch()) {
            assertEquals(Set.of(new Digest(DigestAlgorithm.SHA1, hex("SHA-1"))), response.advertised());
            assertEquals(CONTENT, text(response));
            assertEquals(
                    List.of("/one/" + JAR, "/one/" + JAR + ".sha512", "/one/" + JAR + ".sha256", "/two/" + JAR,
                            "/two/" + JAR + ".sha512", "/two/" + JAR + ".sha256", "/two/" + JAR + ".sha1"),
                    paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 404, 410 })
    void costsOneRequestIfTheArtifactIsMissing(final int status) throws Exception {
        try (var server = serving(Map.of("/one/" + JAR, status(status)));
                var repository = repository(server, 1000, "/one/", "/two/")) {
            final var failure = assertFails(FillException.class, ": status " + status, server, repository, ARTIFACT);

            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            assertEquals(List.of("/one/" + JAR), paths(server));
        }
    }

    @Test
    void failsAtAnotherStatus() throws Exception {
        try (var server = serving(Map.of("/" + JAR, status(403))); var repository = repository(server)) {
            assertFails(IOException.class, ": status 403", server, repository, ARTIFACT);

            assertEquals(1, server.requests().size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { JAR, JAR + ".sha1", JAR + ".asc" })
    void failsAtCompressedFile(final String path) throws Exception {
        try (var server = serving(Map.of("/" + path, file(CONTENT, "Content-Encoding: gzip")));
                var repository = repository(server)) {
            assertFails(IOException.class, ": status 200 with a Content-Encoding, although none was asked for", server,
                    repository, new MavenFile(path));

            assertEquals(1, server.requests().size());
        }
    }

    @Test
    void refusesArtifactLargerThanAllowed() throws Exception {
        try (var server = serving(Map.of("/" + JAR, file(CONTENT)));
                var repository = repository(server, CONTENT.length() - 1)) {
            assertFails(IOException.class, ": a body larger than allowed", server, repository, ARTIFACT);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { ".sha1", ".asc" })
    void limitsChecksumFileAndSignature(final String suffix) throws Exception {
        final var largest = "-----BEGIN PGP " + "x".repeat(SIDECAR);
        final var text = ".asc".equals(suffix) ? largest.substring(0, SIDECAR)
                : (hex("SHA-1") + " " + largest).substring(0, SIDECAR);
        try (var server = serving(Map.of("/" + JAR + suffix, file(text), "/g/a/1/a-1.pom" + suffix, file(text + "x")));
                // The limit on artifacts is none for these.
                var repository = repository(server, 1)) {
            try (var response = repository.source(new MavenFile(JAR + suffix)).fetch()) {
                assertEquals(OptionalLong.of(SIDECAR), response.length());
            }
            assertFails(IOException.class, ": a body larger than allowed", server, repository,
                    new MavenFile("g/a/1/a-1.pom" + suffix));
        }
    }

    @ParameterizedTest
    @CsvSource({ ".sha1, '%s  a-1.jar\n'", ".asc, '-----BEGIN PGP SIGNATURE-----\nÿ\n'" })
    void passesChecksumFileAndSignatureOnAsTheyAre(final String suffix, final String form) throws Exception {
        final var body = form.formatted(hex("SHA-1"));
        try (var server = serving(Map.of("/" + JAR + suffix, file(body, "Content-Type: text/x-sidecar")));
                var repository = repository(server);
                var response = repository.source(new MavenFile(JAR + suffix)).fetch()) {
            assertEquals(Set.of(), response.advertised());
            assertEquals(OptionalLong.of(body.length()), response.length());
            assertEquals(Optional.of("text/x-sidecar"), response.contentType());
            assertArrayEquals(body.getBytes(StandardCharsets.ISO_8859_1), response.body().readAllBytes());
            assertEquals(List.of("/" + JAR + suffix), paths(server));
        }
    }

    @ParameterizedTest
    @CsvSource({ ".sha1, checksum file", ".sha256, checksum file", ".asc, signature" })
    void refusesFileThatIsNotWhatItsNameSays(final String suffix, final String kind) throws Exception {
        try (var server = serving(Map.of("/" + JAR + suffix, file("<html></html>")));
                var repository = repository(server)) {
            assertFails(IOException.class, ": not the " + kind + " that was asked for", server, repository,
                    new MavenFile(JAR + suffix));
        }
    }

    @Test
    void recordsFirstUseAndDemandsChecksumForArtifactsOnly() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var resource = repository.resource(ARTIFACT);

            assertEquals("releases", resource.key().repository());
            assertTrue(resource.key().upstream().startsWith("localhost:" + server.port() + "#"));
            assertEquals(JAR, resource.key().path());
            assertTrue(resource.immutable());
            assertEquals(Verification.CORRUPTION_CHECKED, resource.minimum());
            for (final var suffix : List.of(".sha1", ".asc")) {
                final var other = repository.resource(new MavenFile(JAR + suffix));
                assertFalse(other.immutable());
                assertEquals(Verification.UNVERIFIED, other.minimum());
            }
        }
    }

    /** ADR-17: what is cached stays under its key while the first mirror does. */
    @Test
    void keyChangesWithTheFirstMirrorOnly() throws Exception {
        final var url = "https://one.example/";
        final var first = TestUpstream.loggingIn(url, "user", "made-up");
        final var publicUrl = "https://nucleus.example/maven/";
        final var access = Set.of("ci");
        final var quota = Optional.<Long>empty();
        final var key = key(publicUrl, access, quota, first);

        for (final var changed : List.of(TestUpstream.loggingIn(url, "user", "another"),
                TestUpstream.loggingIn(url, "another", "made-up"),
                TestUpstream.loggingIn("https://two.example/", "user", "made-up"))) {
            assertNotEquals(key, key(publicUrl, access, quota, changed));
        }
        assertEquals(key, key(publicUrl, access, quota, first,
                TestUpstream.loggingIn("https://two.example/", "user", "made-up")));
        assertEquals(key, key(publicUrl, access, Optional.of(1L << 20), first));
        assertEquals(key, key("https://other.example/m2/", access, quota, first));
        assertEquals(key, key(publicUrl, Set.of("ci", "another"), quota, first));
    }

    /** What {@link #ARTIFACT} is cached under in a repository that is configured like this. */
    private static ResourceKey key(final String publicUrl, final Set<String> access, final Optional<Long> quota,
            final Upstream... mirrors) throws GeneralSecurityException, IOException {
        try (var repository = new MavenRepository(new Repository("releases", Format.MAVEN, URI.create(publicUrl),
                access, List.of(mirrors), quota, FRESHNESS, Set.of()), 1000, (host, cause) -> {
                }, Duration.ofMinutes(1))) {
            return repository.resource(ARTIFACT).key();
        }
    }

    /**
     * The artifact's body never ends, so that the server only gets past it once the connection is gone. The checksum
     * file fails in the given way.
     */
    @ParameterizedTest
    @ValueSource(strings = { "cut off", "too large", "unavailable" })
    void closesTheArtifactIfChecksumCannotBeFetched(final String failure) throws Exception {
        final var gone = new CountDownLatch(1);
        try (var server = TestUpstream.byHead((head, out) -> {
            if (("/" + JAR).equals(requested(head))) {
                try {
                    TestUpstream.trickle(out, TestUpstream.response(200, "", "Content-Length: 1000"), "x",
                            Duration.ofMillis(50));
                } finally {
                    gone.countDown();
                }
            }
            switch (failure) {
                case "cut off" -> {
                    TestUpstream.send(out, TestUpstream.response(200, "abc", "Content-Length: 40"));
                    out.close();
                }
                case "too large" -> TestUpstream.send(out, file("a".repeat(SIDECAR + 1)));
                default -> TestUpstream.send(out, status(503));
            }
        }); var repository = repository(server)) {
            final var thrown = assertThrows(IOException.class, () -> repository.source(ARTIFACT).fetch());

            assertEquals("unavailable".equals(failure), thrown instanceof UpstreamUnavailableException);
            assertEquals(3, server.requests().size());
            assertTrue(gone.await(10, TimeUnit.SECONDS), "the artifact's connection is still open");
        }
    }

    @Test
    void asksNothingOnceClosed() throws Exception {
        try (var server = serving(Map.of("/" + JAR, file(CONTENT)))) {
            final var repository = repository(server);
            repository.close();

            assertThrows(IOException.class, () -> repository.source(ARTIFACT).fetch());

            assertEquals(List.of(), server.requests());
        }
    }

    @Test
    void reportsRefusedAddressToTheListener() throws Exception {
        final var refused = new CopyOnWriteArrayList<String>();
        try (var server = serving(Map.of())) {
            final var allowed = TestUpstream.upstream(server.url("localhost", "/"));
            // Without the range that would allow the loopback address.
            final var mirror =
                    new Upstream(allowed.url(), Optional.empty(), Set.of(), List.of(), allowed.authorities());
            try (var repository = repository(List.of(mirror), 1000,
                    (host, cause) -> refused.add(host + " " + cause.getClass().getSimpleName()))) {
                assertThrows(IOException.class, () -> repository.source(ARTIFACT).fetch());
            }

            assertEquals(List.of("localhost:" + server.port() + " " + "RefusedAddressException"), refused);
        }
    }

    /**
     * SHA-256 is redirected to an address that the certificate is not for, and the listener, which is told of it, has a
     * defect. SHA-512, asked for at once, gives a checksum.
     */
    @Test
    void failsAtDefectInOneOfTwoRequests() throws Exception {
        final var defect = new UnsupportedOperationException("a defect");
        try (var server = TestUpstream.byHead((head, out) -> {
            final var path = requested(head);
            TestUpstream.send(out,
                    path.endsWith(".sha256") ? TestUpstream.response(302, "",
                            "Location: https://127.0.0.1:" + port(head), "Content-Length: 0")
                            : file(path.endsWith(".sha512") ? hex("SHA-512") : CONTENT));
        })) {
            final var allowed = TestUpstream.upstream(server.url("localhost", "/"));
            final var mirror = new Upstream(allowed.url(), Optional.empty(), Set.of("127.0.0.1:" + server.port()),
                    allowed.privateAddresses(), allowed.authorities());
            try (var repository = repository(List.of(mirror), 1000, (host, cause) -> {
                throw defect;
            })) {
                final var failure = assertThrows(CompletionException.class, () -> repository.source(ARTIFACT).fetch());

                assertSame(defect, failure.getCause());
            }
        }
    }

    private static CacheFills fills(final Path root, final Digest... denied) throws IOException {
        return new CacheFills(BlobStore.open(root, new InMemoryCacheIndex(),
                new StoreLimits(Long.MAX_VALUE, Map.of(), 0), new DenyRules(Set.of(denied), Map.of())),
                FillLimits.defaults(), (key, cause) -> {
                }, Thread::startVirtualThread);
    }

    private static FillException refusal(final CacheFills fills, final MavenRepository repository) {
        try (var request = fills.request(repository.resource(ARTIFACT), "client", repository.source(ARTIFACT))) {
            return assertThrows(FillException.class, request::open);
        }
    }

    /**
     * The artifact's body never ends, so that only a refusal before the download gets an answer. SHA-512 alone would
     * not tell the store what the content is.
     */
    @Test
    void storeRefusesDeniedArtifactBeforeTheDownload(@TempDir final Path root) throws Exception {
        final var fills = fills(root, new Digest(DigestAlgorithm.SHA256, hex("SHA-256")));
        try (var server = TestUpstream.byHead((head, out) -> {
            switch (requested(head)) {
                case "/" + JAR + ".sha512" -> TestUpstream.send(out, file(hex("SHA-512")));
                case "/" + JAR + ".sha256" -> TestUpstream.send(out, file(hex("SHA-256")));
                default -> TestUpstream.trickle(out, TestUpstream.response(200, "", "Content-Length: 1000"), "x",
                        Duration.ofMillis(50));
            }
        }); var repository = repository(server)) {
            assertEquals(FillException.Reason.DENIED, refusal(fills, repository).reason());
        }
    }

    /** Both have to match, so a mirror whose checksums contradict each other is not believed. */
    @ParameterizedTest
    @ValueSource(strings = { ".sha512", ".sha256" })
    void storeRefusesArtifactIfOneStrongChecksumIsWrong(final String wrong, @TempDir final Path root) throws Exception {
        final var files = new HashMap<>(Map.of("/" + JAR, file(CONTENT), "/" + JAR + ".sha512", file(hex("SHA-512")),
                "/" + JAR + ".sha256", file(hex("SHA-256"))));
        files.computeIfPresent("/" + JAR + wrong, (_, right) -> right.replaceAll("[0-9a-f]{64}", "0".repeat(64)));
        final var fills = fills(root);
        try (var server = serving(files); var repository = repository(server)) {
            assertInstanceOf(UntrustedContentException.class, refusal(fills, repository).getCause());
        }
    }

    /** The first mirror's 404 is remembered for a minute, one of a later mirror is not. */
    @ParameterizedTest
    @CsvSource({ "404, 1", "503, 4" })
    void remembersOnlyWhatTheFirstMirrorDoesNotHave(final int first, final int requests, @TempDir final Path root)
            throws Exception {
        final var fills = fills(root);
        try (var server = serving(Map.of("/one/" + JAR, status(first)));
                var repository = repository(server, 1000, "/one/", "/two/")) {
            for (var i = 0; i < 2; i++) {
                assertEquals(FillException.Reason.NOT_FOUND, refusal(fills, repository).reason());
            }
            assertEquals(requests, server.requests().size());
        }
    }

    /** The repository's own freshness, which is zero here, is for content that can change. */
    @ParameterizedTest
    @ValueSource(strings = { "", ".sha1", ".asc" })
    void asksForStoredFilesOnlyOnce(final String suffix, @TempDir final Path root) throws Exception {
        final var file = new MavenFile(JAR + suffix);
        final var fills = fills(root);
        try (var server = serving(Map.of("/" + JAR, file(CONTENT), "/" + JAR + ".sha1", file(hex("SHA-1")),
                "/" + JAR + ".asc", file("-----BEGIN PGP SIGNATURE-----"))); var repository = repository(server)) {
            var asked = 0;
            for (var i = 0; i < 2; i++) {
                try (var request = fills.request(repository.resource(file), "client", repository.source(file))) {
                    request.open().close();
                }
                asked = i == 0 ? server.requests().size() : asked;
            }
            assertEquals(asked, server.requests().size());
        }
    }

    private static Stream<String> checksums() {
        return Stream.of(hex("SHA-1"), "0".repeat(40), "");
    }

    /** With the store and the fills that serve the artifact: only a right checksum lets it through. */
    @ParameterizedTest
    @MethodSource("checksums")
    void storeRefusesArtifactWithoutRightChecksum(final String checksum, @TempDir final Path root) throws Exception {
        final var files = checksum.isEmpty() ? Map.of("/" + JAR, file(CONTENT))
                : Map.of("/" + JAR, file(CONTENT), "/" + JAR + ".sha1", file(checksum));
        final var fills = fills(root);
        try (var server = serving(files);
                var repository = repository(server);
                var request = fills.request(repository.resource(ARTIFACT), "client", repository.source(ARTIFACT))) {
            if (checksum.equals(hex("SHA-1"))) {
                request.open().close();
            } else {
                final var failure = assertThrows(FillException.class, request::open);
                assertInstanceOf(UntrustedContentException.class, failure.getCause());
            }
        }
    }
}
