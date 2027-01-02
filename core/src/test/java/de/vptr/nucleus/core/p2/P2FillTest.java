package de.vptr.nucleus.core.p2;

import static de.vptr.nucleus.core.p2.P2RepositoryTest.ARTIFACT;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.ARTIFACT_PATH;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.COMPOSITE;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.CONTENT;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.DOCUMENT;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.JAR_PATH;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.XML_PATH;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.hex;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.jar;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.listed;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.repository;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.requested;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.upstream.TestUpstream;

/** What becomes of the files of a p2 repository in the store. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class P2FillTest {

    private static final Digest SHA256 = new Digest(DigestAlgorithm.SHA256, hex(DigestAlgorithm.SHA256));

    /** All of the stored content, one {@code char} per byte. */
    private static String content(final CacheFills fills, final Resource resource, final ContentSource source)
            throws IOException {
        try (var request = fills.request(resource, "client", source); var reader = request.open()) {
            final var content = ByteBuffer.allocate(4096);
            var read = 0;
            while (read >= 0) {
                read = reader.read(content);
            }
            return new String(content.array(), 0, content.position(), ISO_8859_1);
        }
    }

    /** A repository whose documents are never current, so that each request refreshes them. */
    private static P2Repository refreshing(final TestUpstream server) throws GeneralSecurityException, IOException {
        final var configured = new Repository("p2", Format.P2, URI.create(P2RepositoryTest.PUBLIC_URL),
                Set.of(Repository.ANONYMOUS), server.mirrors(), Optional.empty(),
                new Freshness(Duration.ZERO, Duration.ofHours(1), false), Set.of(), Optional.empty());
        return new P2Repository(configured, List.of(configured), 100_000, (host, cause) -> {
        }, (document, what) -> {
        }, Duration.ofMinutes(1), new ParsePlaces(2));
    }

    private static FillException refusal(final CacheFills fills, final P2Repository repository,
            final String... checksums) throws IOException {
        return TestFills.refusal(fills, repository.resource(ARTIFACT),
                repository.source(ARTIFACT, listed(repository, checksums)));
    }

    /** Into two stores, so that the second is a fetch of its own and not the copy of the first. */
    @ParameterizedTest
    @ValueSource(strings = { JAR_PATH, XML_PATH })
    void storesSameBytesForUnchangedDocument(final String path, @TempDir final Path first, @TempDir final Path second)
            throws Exception {
        final var document = JAR_PATH.equals(path) ? jar(DOCUMENT) : DOCUMENT;
        try (var server = serving(Map.of(path, file(document))); var repository = repository(server)) {
            final var resource = repository.resource(COMPOSITE);

            final var one = content(TestFills.open(first), resource, repository.source(COMPOSITE));
            final var other = content(TestFills.open(second), resource, repository.source(COMPOSITE));

            assertEquals(Digest.sha256Of(one.getBytes(ISO_8859_1)), Digest.sha256Of(other.getBytes(ISO_8859_1)));
            assertEquals(2, server.requests().stream().filter(head -> requested(head).equals(path)).count());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "503", "cut inside the JAR", "cut inside the XML" })
    void servesStoredDocumentIfTheRefreshFails(final String failure, @TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root);
        final var path = "cut inside the XML".equals(failure) ? XML_PATH : JAR_PATH;
        final var document = XML_PATH.equals(path) ? DOCUMENT : jar(DOCUMENT);
        final var answers = new ConcurrentHashMap<>(Map.of(path, file(document)));
        try (var server = TestUpstream.byHead((head, out) -> {
            final var answer = answers.getOrDefault(requested(head), status(404));
            TestUpstream.send(out, answer);
            if (answer.contains("Content-Length: 9999")) {
                out.close();
            }
        }); var repository = refreshing(server)) {
            final var resource = repository.resource(COMPOSITE);
            final var stored = content(fills, resource, repository.source(COMPOSITE));

            answers.put(path, "503".equals(failure) ? status(503)
                    : TestUpstream.response(200, document.substring(0, 45), "Content-Length: 9999"));
            final var asked = server.requests().size();

            assertEquals(stored, content(fills, resource, repository.source(COMPOSITE)));
            assertTrue(server.requests().size() > asked);
        }
    }

    @Test
    void publishesArtifactThatMatchesBothChecksums(@TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root);
        try (var server = serving(Map.of(ARTIFACT_PATH, file(CONTENT))); var repository = repository(server)) {
            final var listed =
                    listed(repository, "sha-256", hex(DigestAlgorithm.SHA256), "sha-512", hex(DigestAlgorithm.SHA512));

            assertEquals(CONTENT, content(fills, repository.resource(ARTIFACT), repository.source(ARTIFACT, listed)));
        }
    }

    @ParameterizedTest
    @CsvSource({ "true, false", "false, true", "false, false" })
    void refusesArtifactThatDoesNotMatchBothChecksums(final boolean sha256, final boolean sha512,
            @TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        try (var server = serving(Map.of(ARTIFACT_PATH, file(CONTENT))); var repository = repository(server)) {
            final var refusal =
                    refusal(fills, repository, "sha-256", sha256 ? hex(DigestAlgorithm.SHA256) : "0".repeat(64),
                            "sha-512", sha512 ? hex(DigestAlgorithm.SHA512) : "0".repeat(128));

            assertInstanceOf(UntrustedContentException.class, refusal.getCause());
            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    @Test
    void refusesArtifactWithoutChecksum(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        try (var server = serving(Map.of(ARTIFACT_PATH, file(CONTENT))); var repository = repository(server)) {
            assertInstanceOf(UntrustedContentException.class, refusal(fills, repository).getCause());
            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    /** The body never comes, so only a refusal that does not wait for it can end in time. */
    @Test
    void refusesDeniedArtifactBeforeItsBody(@TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root, SHA256);
        try (var server = TestUpstream.byHead((head, out) -> TestUpstream.send(out,
                TestUpstream.response(200, "", "Content-Length: " + CONTENT.length())));
                var repository = repository(server)) {
            assertEquals(FillException.Reason.DENIED,
                    refusal(fills, repository, "sha-256", hex(DigestAlgorithm.SHA256)).reason());
        }
    }

    @Test
    void refusesOtherBytesOfLaterMirror(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        final var files =
                Map.of("/one" + ARTIFACT_PATH, status(503), "/two" + ARTIFACT_PATH, file("T" + CONTENT.substring(1)));
        try (var server = serving(files); var repository = repository(server, "/one/", "/two/")) {
            final var refusal = refusal(fills, repository, "sha-256", hex(DigestAlgorithm.SHA256));

            assertInstanceOf(UntrustedContentException.class, refusal.getCause());
            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    @Test
    void servesStoredDocumentWhileCurrent(@TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root);
        try (var server = serving(Map.of(JAR_PATH, file(jar(DOCUMENT)))); var repository = repository(server)) {
            final var resource = repository.resource(COMPOSITE);
            final var stored = content(fills, resource, repository.source(COMPOSITE));

            assertEquals(stored, content(fills, resource, repository.source(COMPOSITE)));
            assertEquals(1, server.requests().size());
            assertTrue(stored.startsWith("PK"));
        }
    }

    /**
     * Each but the last is a 200 that is refused, so the stored document stands in. A JAR that is cut short arrives
     * whole here: its length is that of what is left of it.
     */
    @ParameterizedTest
    @ValueSource(strings = { "no ZIP", "a wrong checksum", "cut inside the entry", "cut after the entry",
            "another root", "403" })
    void keepsStoredDocumentIfItsRefreshIsRefused(final String answer, @TempDir final Path root) throws Exception {
        final var jar = jar(DOCUMENT);
        final var files = new ConcurrentHashMap<>(Map.of(JAR_PATH, file(jar)));
        final var changed = Map.of(JAR_PATH, switch (answer) {
            case "no ZIP" -> file("<html></html>");
            case "a wrong checksum" ->
                file(new String(P2RepositoryTest.damaged(COMPOSITE.entry(), DOCUMENT), ISO_8859_1));
            case "cut inside the entry" -> file(jar.substring(0, 45));
            // Inside the descriptor that follows the entry's data.
            case "cut after the entry" -> file(jar.substring(0, jar.indexOf("PK\7\10") + 4));
            case "another root" -> file(jar("<project/>"));
            default -> status(403);
        });
        try (var server = serving(files); var repository = refreshing(server)) {
            TestFills.assertRefresh(root, repository.resource(COMPOSITE), repository.source(COMPOSITE), server, files,
                    changed, !"403".equals(answer));
        }
    }
}
