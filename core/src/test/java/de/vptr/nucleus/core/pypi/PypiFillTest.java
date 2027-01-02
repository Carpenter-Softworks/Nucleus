package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.CONTENT;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.CORE;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.DISTRIBUTION;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.FILE;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.FILE_METADATA;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.HTML;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.JSON;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.METADATA;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.PAGE;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.PUBLIC_URL;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.TYPE;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.digests;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.entry;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.hex;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.page;
import static de.vptr.nucleus.core.pypi.PypiRepositoryTest.repository;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.requested;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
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

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.TestUpstream;

/** What becomes of the files of a PyPI repository in the store. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PypiFillTest {

    private static Map<String, String> served() throws NoSuchAlgorithmException {
        return Map.of(PAGE, PypiRepositoryTest.right(FILE), FILE, file(CONTENT), FILE_METADATA, file(CORE));
    }

    private static Digest sha256(final String content) {
        return Digest.sha256Of(content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void recordsTheFirstUseOfFileAndMetadataApart(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        try (var server = serving(served()); var repository = repository(server)) {
            for (var i = 0; i < 2; i++) {
                assertEquals(CONTENT,
                        TestFills.content(fills, repository.resource(DISTRIBUTION), repository.source(DISTRIBUTION)));
                assertEquals(CORE,
                        TestFills.content(fills, repository.resource(METADATA), repository.source(METADATA)));
            }

            // The page that was read for the file serves its metadata.
            assertEquals(3, server.requests().size());
            assertEquals(sha256(CONTENT), index.claimFirstUse(
                    new ResourceKey("pypi", "another", "demo/demo-1.0.tar.gz"), Digest.sha256Of(new byte[0])));
            assertEquals(sha256(CORE), index.claimFirstUse(
                    new ResourceKey("pypi", "another", "demo/demo-1.0.tar.gz/metadata"), Digest.sha256Of(new byte[0])));
        }
    }

    @Test
    void servesFileWithMd5Alone(@TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root);
        final var page = page(entry(FILE, digests("hashes", "md5", hex("MD5", CONTENT))));
        try (var server = serving(Map.of(PAGE, page, FILE, file(CONTENT))); var repository = repository(server)) {
            assertEquals(CONTENT,
                    TestFills.content(fills, repository.resource(DISTRIBUTION), repository.source(DISTRIBUTION)));
        }
    }

    /** The digests of the entry, and what is sent for it. */
    @ParameterizedTest
    @ValueSource(strings = { "wrong sha256", "wrong md5", "none", "blake2b_256", "unreadable", "wrong metadata" })
    void refusesWhatItCannotTrust(final String digest, @TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        final var member = switch (digest) {
            case "wrong sha256" -> digests("hashes", "sha256", hex("SHA-256", "other"));
            case "wrong md5" -> digests("hashes", "md5", hex("MD5", "other"));
            case "blake2b_256" -> digests("hashes", "blake2b_256", "00");
            case "unreadable" -> "\"hashes\":{\"md5\":\"" + hex("MD5", CONTENT) + "\",\"sha256\":\"00\"}";
            case "wrong metadata" -> digests("core-metadata", "sha256", hex("SHA-256", "other"));
            default -> "\"hashes\":{}";
        };
        final var files = Map.of(PAGE, page(entry(FILE, member)), FILE, file(CONTENT), FILE_METADATA, file(CORE));
        try (var server = serving(files); var repository = repository(server)) {
            final var wanted = "wrong metadata".equals(digest) ? METADATA : DISTRIBUTION;

            assertInstanceOf(UntrustedContentException.class,
                    TestFills.refusal(fills, repository.resource(wanted), repository.source(wanted)).getCause());

            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    /** The body never ends, so that a refusal that waited for it would not come in time. */
    @Test
    void refusesDeniedDigestBeforeTheBodyIsRead(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index, new DenyRules(Set.of(sha256(CONTENT)), Map.of()));
        final var page = PypiRepositoryTest.right(FILE);
        try (var server = TestUpstream.byHead((head, out) -> {
            if (FILE.equals(requested(head))) {
                TestUpstream.trickle(out, TestUpstream.response(200, "", "Content-Length: 1000"), "x",
                        Duration.ofMillis(50));
            }
            TestUpstream.send(out, page);
        }); var repository = repository(server)) {
            assertEquals(FillException.Reason.DENIED, TestFills
                    .refusal(fills, repository.resource(DISTRIBUTION), repository.source(DISTRIBUTION)).reason());

            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    /** A rule for a project covers all of it, one for a file its metadata too, one for the metadata only that. */
    @ParameterizedTest
    @CsvSource({ "demo, 4", "demo/demo-1.0.tar.gz, 2", "demo/demo-1.0.tar.gz/metadata, 1" })
    void refusesDeniedPathWithoutAskingTheUpstream(final String path, final int denied, @TempDir final Path root)
            throws Exception {
        final var fills =
                TestFills.open(root, new InMemoryCacheIndex(), new DenyRules(Set.of(), Map.of("pypi", Set.of(path))));
        try (var server = serving(served()); var repository = repository(server)) {
            final var files = List.of(METADATA, DISTRIBUTION, JSON, HTML);
            for (final var file : files.subList(0, denied)) {
                assertEquals(FillException.Reason.DENIED,
                        TestFills.refusal(fills, repository.resource(file), repository.source(file)).reason());
            }
            assertEquals(0, server.requests().size());

            for (final var file : files.subList(denied, files.size())) {
                assertFalse(TestFills.content(fills, repository.resource(file), repository.source(file)).isEmpty());
            }
        }
    }

    @Test
    void storesEachRepresentationAsNucleusWritesIt(@TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root);
        try (var server = serving(served()); var repository = repository(server)) {
            for (final var page : List.of(JSON, HTML)) {
                final var written = TestFills.content(fills, repository.resource(page), repository.source(page));

                assertTrue(written.contains(PUBLIC_URL + "demo/demo-1.0.tar.gz"), written);
                assertEquals(written, TestFills.content(fills, repository.resource(page), repository.source(page)));
            }
            assertEquals(2, server.requests().size());
        }
    }

    @Test
    void publishesNothingOfPageThatCannotBeParsed(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        try (var server = serving(Map.of(PAGE, file("{\"files\":", TYPE))); var repository = repository(server)) {
            // The file is looked up in what was read for the page before it.
            final var requests = List.of(1, 2, 2, 3);
            final var wanted = List.of(JSON, HTML, DISTRIBUTION, JSON);
            for (var i = 0; i < wanted.size(); i++) {
                final var file = wanted.get(i);
                assertEquals(FillException.Reason.FAILED,
                        TestFills.refusal(fills, repository.resource(file), repository.source(file)).reason());
                assertEquals(requests.get(i), server.requests().size());
            }
            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    /**
     * What the first mirror does not list is remembered for a minute, what a later one does not is not: a file, its
     * metadata, and metadata without a digest. Each fill has a repository of its own, since a page that is kept would
     * hide whether the upstream is asked again.
     */
    @ParameterizedTest
    @CsvSource({ "404, file, 1", "404, metadata, 1", "404, no digest, 1", "503, file, 4", "503, metadata, 4",
            "503, no digest, 4" })
    void remembersOnlyWhatTheFirstMirrorDoesNotList(final int first, final String kind, final int requests,
            @TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root);
        final var missing = "no digest".equals(kind) ? page(entry(FILE)) : page();
        final var files = first == 404 ? Map.of("/one" + PAGE, missing)
                : Map.of("/one" + PAGE, status(first), "/two" + PAGE, missing);
        try (var server = serving(files)) {
            final var wanted = "file".equals(kind) ? DISTRIBUTION : METADATA;
            for (var i = 0; i < 2; i++) {
                try (var repository = repository(server, 1000, "/one/", "/two/")) {
                    assertEquals(FillException.Reason.NOT_FOUND,
                            TestFills.refusal(fills, repository.resource(wanted), repository.source(wanted)).reason());
                }
            }
            assertEquals(requests, server.requests().size());
        }
    }

    /** Each but a 403 is a 200 that is refused, so the stored page stands in. */
    @ParameterizedTest
    @CsvSource({ "true, another type", "true, no JSON", "true, no list of files", "true, 403", "false, another type",
            "false, no JSON", "false, no list of files", "false, 403" })
    void keepsStoredPageIfItsRefreshIsRefused(final boolean json, final String answer, @TempDir final Path root)
            throws Exception {
        final var wanted = json ? JSON : HTML;
        final var files = new ConcurrentHashMap<>(Map.of(PAGE, page(entry(FILE))));
        final var changed = Map.of(PAGE, switch (answer) {
            case "another type" -> file("<html></html>", "Content-Type: text/html");
            case "no JSON" -> file("<html>", TYPE);
            case "no list of files" -> file("{\"files\":{}}", TYPE);
            default -> status(403);
        });
        try (var server = serving(files); var repository = repository(server)) {
            TestFills.assertRefresh(root, repository.resource(wanted), repository.source(wanted), server, files,
                    changed, !"403".equals(answer));
        }
    }
}
