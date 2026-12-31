package de.vptr.nucleus.core.maven;

import static de.vptr.nucleus.core.maven.MavenMetadataTest.DOCUMENT;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.ARTIFACT;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.CONTENT;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.JAR;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.METADATA;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.hex;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.repository;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.requested;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.fill.BlobRequest;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.upstream.TestUpstream;

/** What becomes of the files of a Maven repository in the store. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MavenFillTest {

    private static final String TIMESTAMPED = "g/a/1-SNAPSHOT/a-1-20261226.101500-3.jar";

    private static FillException refusal(final CacheFills fills, final MavenRepository repository) {
        return TestFills.refusal(fills, repository.resource(ARTIFACT), repository.source(ARTIFACT));
    }

    /**
     * The artifact's body never ends, so that only a refusal before the download gets an answer. SHA-512 alone would
     * not tell the store what the content is.
     */
    @Test
    void storeRefusesDeniedArtifactBeforeTheDownload(@TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root, new Digest(DigestAlgorithm.SHA256, hex("SHA-256")));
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
        final var fills = TestFills.open(root);
        try (var server = serving(files); var repository = repository(server)) {
            assertInstanceOf(UntrustedContentException.class, refusal(fills, repository).getCause());
        }
    }

    /** The first mirror's 404 is remembered for a minute, one of a later mirror is not. */
    @ParameterizedTest
    @CsvSource({ "404, 1", "503, 4" })
    void remembersOnlyWhatTheFirstMirrorDoesNotHave(final int first, final int requests, @TempDir final Path root)
            throws Exception {
        final var fills = TestFills.open(root);
        try (var server = serving(Map.of("/one/" + JAR, status(first)));
                var repository = repository(server, 1000, "/one/", "/two/")) {
            for (var i = 0; i < 2; i++) {
                assertEquals(FillException.Reason.NOT_FOUND, refusal(fills, repository).reason());
            }
            assertEquals(requests, server.requests().size());
        }
    }

    /** Gets the file twice and checks that the server is asked for it the first time only. */
    private static void assertAsksOnce(final CacheFills fills, final MavenRepository repository,
            final TestUpstream server, final MavenFile file) throws IOException {
        var asked = 0;
        for (var i = 0; i < 2; i++) {
            try (var request = fills.request(repository.resource(file), "client", repository.source(file))) {
                request.open().close();
            }
            asked = i == 0 ? server.requests().size() : asked;
        }
        assertEquals(asked, server.requests().size());
    }

    /** The repository's own freshness, which is zero here, is for content that can change. */
    @ParameterizedTest
    @ValueSource(strings = { "", ".sha1", ".asc" })
    void asksForStoredFilesOnlyOnce(final String suffix, @TempDir final Path root) throws Exception {
        final var file = new MavenFile(JAR + suffix);
        final var fills = TestFills.open(root);
        try (var server = serving(Map.of("/" + JAR, file(CONTENT), "/" + JAR + ".sha1", file(hex("SHA-1")),
                "/" + JAR + ".asc", file("-----BEGIN PGP SIGNATURE-----"))); var repository = repository(server)) {
            assertAsksOnce(fills, repository, server, file);
        }
    }

    /** As a file of a release: not asked for again, and no other bytes are believed for it later. */
    @Test
    void keepsTimestampedSnapshotFileToItsFirstUse(@TempDir final Path root) throws Exception {
        final var file = new MavenFile(TIMESTAMPED);
        final var other = "other content of a jar";
        final var files = new ConcurrentHashMap<>(
                Map.of("/" + TIMESTAMPED, file(CONTENT), "/" + TIMESTAMPED + ".sha1", file(hex("SHA-1"))));
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        try (var server = serving(files); var repository = repository(server)) {
            assertAsksOnce(fills, repository, server, file);

            index.evict(repository.resource(file).key());
            files.put("/" + TIMESTAMPED, file(other));
            files.put("/" + TIMESTAMPED + ".sha1", file(hex("SHA-1", other)));
            try (var request = fills.request(repository.resource(file), "client", repository.source(file))) {
                final var failure = assertThrows(FillException.class, request::open);
                assertInstanceOf(UntrustedContentException.class, failure.getCause());
            }
        }
    }

    @Test
    void asksForMetadataAgainOnceItsTtlIsOver(@TempDir final Path root) throws Exception {
        final var file = new MavenFile(METADATA);
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        try (var server =
                serving(Map.of("/" + METADATA, file(DOCUMENT), "/" + METADATA + ".sha1", file(hex("SHA-1", DOCUMENT))));
                var repository = repository(server, new Freshness(Duration.ofHours(1), Duration.ofDays(1), false))) {
            assertAsksOnce(fills, repository, server, file);

            index.age(repository.resource(file).key(), Duration.ofMinutes(59));
            assertAsksOnce(fills, repository, server, new MavenFile(METADATA + ".sha1"));
            assertEquals(2, server.requests().size());

            index.age(repository.resource(file).key(), Duration.ofMinutes(2));
            assertAsksOnce(fills, repository, server, file);
            assertEquals(4, server.requests().size());
        }
    }

    /** Opens the request and reads its content to the end. */
    private static String content(final BlobRequest request) throws IOException {
        try (var reader = request.open()) {
            final var buffer = ByteBuffer.allocate(1000);
            var count = 0;
            while (count >= 0) {
                count = reader.read(buffer);
            }
            return US_ASCII.decode(buffer.flip()).toString();
        }
    }

    /**
     * These failures of a refresh end in the stored copy. The adapter decides that by passing on the types of the
     * upstream client's exceptions unwrapped.
     */
    @ParameterizedTest
    @ValueSource(strings = { "document cut off", "mirror unavailable", "checksum file cut off" })
    void servesStoredMetadataWhenItsRefreshFails(final String failure, @TempDir final Path root) throws Exception {
        final var file = new MavenFile(METADATA);
        final var changed = DOCUMENT.replace(">g<", ">h<");
        final var failing = new AtomicBoolean();
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        try (var server = TestUpstream.byHead((head, out) -> {
            final var checksum = requested(head).endsWith(".sha1");
            if (!failing.get()) {
                TestUpstream.send(out, file(checksum ? hex("SHA-1", DOCUMENT) : DOCUMENT));
            } else if ("mirror unavailable".equals(failure)) {
                TestUpstream.send(out, status(503));
            } else if ("checksum file cut off".equals(failure) && !checksum) {
                TestUpstream.send(out, file(changed));
            } else {
                TestUpstream.send(out, TestUpstream.response(200, "abc", "Content-Length: 40"));
                out.close();
            }
        }); var repository = repository(server, new Freshness(Duration.ofHours(1), Duration.ofDays(1), false))) {
            assertAsksOnce(fills, repository, server, file);
            index.age(repository.resource(file).key(), Duration.ofMinutes(61));
            failing.set(true);

            try (var request = fills.request(repository.resource(file), "client", repository.source(file))) {
                assertEquals(DOCUMENT, assertDoesNotThrow(() -> content(request)));
            }
            // Two for the stored copy, then the document and, if that arrived whole, its checksum file.
            assertEquals("checksum file cut off".equals(failure) ? 4 : 3, server.requests().size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "0000000000000000000000000000000000000000", "" })
    void storeRefusesMetadataWithoutRightChecksum(final String checksum, @TempDir final Path root) throws Exception {
        final var file = new MavenFile(METADATA);
        final var files = checksum.isEmpty() ? Map.of("/" + METADATA, file(DOCUMENT))
                : Map.of("/" + METADATA, file(DOCUMENT), "/" + METADATA + ".sha1", file(checksum));
        final var fills = TestFills.open(root);
        try (var server = serving(files);
                var repository = repository(server);
                var request = fills.request(repository.resource(file), "client", repository.source(file))) {
            final var failure = assertThrows(FillException.class, request::open);

            assertInstanceOf(UntrustedContentException.class, failure.getCause());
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
        final var fills = TestFills.open(root);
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

    /** Each but the last is a 200 that is refused, so the stored metadata stands in. */
    @ParameterizedTest
    @ValueSource(strings = { "web page", "another root", "above 1 MiB", "no checksum file", "wrong checksum", "403" })
    void keepsStoredMetadataIfItsRefreshIsRefused(final String answer, @TempDir final Path root) throws Exception {
        final var file = new MavenFile(METADATA);
        final var document = "/" + METADATA;
        final var other = DOCUMENT.replace(">g<", ">h<");
        final var files = new ConcurrentHashMap<>(
                Map.of(document, file(DOCUMENT), document + ".sha1", file(hex("SHA-1", DOCUMENT))));
        final var changed = switch (answer) {
            case "web page" -> Map.of(document, file("<!DOCTYPE html><html></html>"));
            case "another root" -> Map.of(document, file("<project/>"));
            case "above 1 MiB" -> Map.of(document, file(DOCUMENT + " ".repeat(1 << 20)));
            case "no checksum file" -> Map.of(document, file(other), document + ".sha1", status(404));
            case "wrong checksum" -> Map.of(document, file(other));
            default -> Map.of(document, status(403));
        };
        try (var server = serving(files);
                var repository = repository(server, new Freshness(Duration.ofHours(1), Duration.ofDays(1), false))) {
            TestFills.assertRefresh(root, repository.resource(file), repository.source(file), server, files, changed,
                    !"403".equals(answer));
        }
    }
}
