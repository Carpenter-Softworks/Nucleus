package de.vptr.nucleus.core.npm;

import static de.vptr.nucleus.core.npm.NpmRepositoryTest.CONTENT;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.FILE;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.FULL;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.LISTING;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.PUBLIC_URL;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.SINGLE;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.TARBALL;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.dist;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.hex;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.member;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.repository;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.right;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.single;
import static de.vptr.nucleus.core.npm.NpmRepositoryTest.sri;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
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
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StoreLimits;
import de.vptr.nucleus.core.upstream.TestUpstream;

/** What becomes of the files of an npm repository in the store. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NpmFillTest {

    private static CacheFills fills(final Path root, final CacheIndex index, final DenyRules rules) throws IOException {
        return new CacheFills(BlobStore.open(root, index, new StoreLimits(Long.MAX_VALUE, Map.of(), 0), rules),
                FillLimits.defaults(), (key, cause) -> {
                }, Thread::startVirtualThread);
    }

    private static CacheFills fills(final Path root) throws IOException {
        return fills(root, new InMemoryCacheIndex(), new DenyRules(Set.of(), Map.of()));
    }

    private static FillException refusal(final CacheFills fills, final NpmRepository repository, final NpmFile file) {
        try (var request = fills.request(repository.resource(file), "client", repository.source(file))) {
            return assertThrows(FillException.class, request::open);
        }
    }

    /** All of the content, whose length was declared. */
    private static String content(final CacheFills fills, final NpmRepository repository, final NpmFile file)
            throws IOException {
        try (var request = fills.request(repository.resource(file), "client", repository.source(file));
                var reader = request.open()) {
            final var buffer = ByteBuffer.allocate(Math.toIntExact(reader.description().length()));
            while (buffer.hasRemaining()) {
                reader.read(buffer);
            }
            assertEquals(-1, reader.read(ByteBuffer.allocate(1)));
            return new String(buffer.array(), StandardCharsets.UTF_8);
        }
    }

    private static void serveTarball(final Map<String, String> files, final TestUpstream server)
            throws NoSuchAlgorithmException {
        files.put(SINGLE, file(single(right(server))));
        files.put(FILE, file(CONTENT));
    }

    @Test
    void publishesTarballAndRecordsItsFirstUse(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = fills(root, index, new DenyRules(Set.of(), Map.of()));
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            serveTarball(files, server);

            assertEquals(CONTENT, content(fills, repository, TARBALL));
            assertEquals(CONTENT, content(fills, repository, TARBALL));

            assertEquals(2, server.requests().size());
            assertEquals(Digest.sha256Of(CONTENT.getBytes(StandardCharsets.UTF_8)),
                    index.claimFirstUse(new ResourceKey("npm", "another", "pkg/1.0.0"), Digest.sha256Of(new byte[0])));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "wrong integrity", "wrong shasum", "neither" })
    void refusesTarballThatItCannotTrust(final String digest, @TempDir final Path root) throws Exception {
        final var fills = fills(root);
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(SINGLE, file(single(switch (digest) {
                case "wrong integrity" -> dist(server, FILE, member("integrity", sri("SHA-512")));
                case "wrong shasum" -> dist(server, FILE, member("shasum", hex("SHA-1")));
                default -> dist(server, FILE);
            })));
            files.put(FILE, file("neither".equals(digest) ? CONTENT : "T" + CONTENT.substring(1)));

            assertInstanceOf(UntrustedContentException.class, refusal(fills, repository, TARBALL).getCause());
        }
    }

    @Test
    void refusesDeniedPathWithoutAskingTheUpstream(@TempDir final Path root) throws Exception {
        final var fills = fills(root, new InMemoryCacheIndex(), new DenyRules(Set.of(), Map.of("npm", Set.of("pkg"))));
        try (var server = serving(Map.of()); var repository = repository(server)) {
            for (final var file : List.of(FULL, new NpmFile.Metadata("pkg", true), TARBALL)) {
                assertEquals(FillException.Reason.DENIED, refusal(fills, repository, file).reason());
            }

            assertEquals(0, server.requests().size());
        }
    }

    /** npm names no SHA-256, so this is only known once the tarball is there. */
    @Test
    void doesNotPublishTarballWhoseContentIsDenied(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = fills(root, index,
                new DenyRules(Set.of(Digest.sha256Of(CONTENT.getBytes(StandardCharsets.UTF_8))), Map.of()));
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            serveTarball(files, server);

            assertEquals(FillException.Reason.DENIED, refusal(fills, repository, TARBALL).reason());

            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    @Test
    void storesTheDocumentRewritten(@TempDir final Path root) throws Exception {
        final var fills = fills(root);
        final var document = "{\"versions\":{\"1.0.0\":{\"dist\":{\"tarball\":\"https://elsewhere/a.tgz\"}}}}";
        try (var server = serving(Map.of(LISTING, file(document))); var repository = repository(server)) {
            final var expected = document.replace("https://elsewhere/a.tgz", PUBLIC_URL + "pkg/-/pkg-1.0.0.tgz");

            assertEquals(expected, content(fills, repository, FULL));
            assertEquals(expected, content(fills, repository, FULL));

            assertEquals(1, server.requests().size());
        }
    }

    @Test
    void publishesNothingOfDocumentThatCannotBeParsed(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = fills(root, index, new DenyRules(Set.of(), Map.of()));
        try (var server = serving(Map.of(LISTING, file("{\"versions\":"))); var repository = repository(server)) {
            for (var i = 1; i <= 2; i++) {
                assertEquals(FillException.Reason.FAILED, refusal(fills, repository, FULL).reason());
                assertEquals(i, server.requests().size());
            }
            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    /** The first mirror's 404 is remembered for a minute, one of a later mirror is not. */
    @ParameterizedTest
    @CsvSource({ "404, 2", "503, 6" })
    void remembersOnlyWhatTheFirstMirrorDoesNotList(final int first, final int requests, @TempDir final Path root)
            throws Exception {
        final var fills = fills(root);
        final var missing = file("{\"versions\":{}}");
        final var files = first == 404 ? Map.of("/one" + LISTING, missing)
                : Map.of("/one" + SINGLE, status(first), "/two" + LISTING, missing);
        try (var server = serving(files); var repository = repository(server, 1000, "/one/", "/two/")) {
            for (var i = 0; i < 2; i++) {
                assertEquals(FillException.Reason.NOT_FOUND, refusal(fills, repository, TARBALL).reason());
            }
            assertEquals(requests, server.requests().size());
        }
    }
}
