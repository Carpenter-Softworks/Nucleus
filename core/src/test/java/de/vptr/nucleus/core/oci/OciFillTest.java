package de.vptr.nucleus.core.oci;

import static de.vptr.nucleus.core.oci.OciRepositoryTest.BLOB;
import static de.vptr.nucleus.core.oci.OciRepositoryTest.BY_DIGEST;
import static de.vptr.nucleus.core.oci.OciRepositoryTest.CONTENT;
import static de.vptr.nucleus.core.oci.OciRepositoryTest.DOCUMENT;
import static de.vptr.nucleus.core.oci.OciRepositoryTest.TAG;
import static de.vptr.nucleus.core.oci.OciRepositoryTest.blob;
import static de.vptr.nucleus.core.oci.OciRepositoryTest.manifest;
import static de.vptr.nucleus.core.oci.OciRepositoryTest.repository;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.upstream.TestUpstream;

/** What becomes of the files of an OCI repository in the store. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class OciFillTest {

    /** At most 64 KiB, and above it, where readers get the content while it arrives. */
    private static final int SMALL = 100;
    private static final int LARGE = 200 * 1024;

    private static String content(final CacheFills fills, final OciRepository repository, final OciFile file)
            throws IOException {
        return TestFills.content(fills, repository.resource(file), repository.source(file));
    }

    @ParameterizedTest
    @ValueSource(ints = { SMALL, LARGE })
    void publishesBlobThatHasTheDigestOfItsPath(final int length, @TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root);
        final var content = "x".repeat(length);
        final var sha512 = new OciFile.Blob("app", Digest.ofBytes(DigestAlgorithm.SHA512,
                DigestAlgorithm.SHA512.newMessageDigest().digest(content.getBytes(StandardCharsets.US_ASCII))));
        final var sha256 = blob(content);
        try (var server = serving(Map.of("/v2/" + sha256.path(), file(content), "/v2/" + sha512.path(), file(content)));
                var repository = repository(LARGE, server.mirrors())) {
            for (final var blob : List.of(sha256, sha512, sha256, sha512)) {
                assertEquals(content, content(fills, repository, blob));
            }

            assertEquals(2, server.requests().size());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { SMALL, LARGE })
    void refusesBlobWithAnotherDigest(final int length, @TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        final var asked = blob("x".repeat(length));
        try (var server = serving(Map.of("/v2/" + asked.path(), file("y".repeat(length))));
                var repository = repository(LARGE, server.mirrors())) {
            final var failure = assertThrows(IOException.class, () -> content(fills, repository, asked));

            assertInstanceOf(UntrustedContentException.class,
                    failure instanceof FillException ? failure.getCause() : failure);
            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { SMALL, LARGE })
    void refusesBlobThatHidesManifest(final int length, @TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        final var hidden = "{\"annotations\":{\"a\":\"" + "x".repeat(length) + "\"},\"layers\":[{\"urls\":[]}]}";
        final var blob = blob(hidden);
        try (var server = serving(Map.of("/v2/" + blob.path(), file(hidden)));
                var repository = repository(2 * LARGE, server.mirrors())) {
            // The fill fails before it gives out any of the blob.
            final var failure = assertThrows(FillException.class, () -> content(fills, repository, blob));

            final var refusal = assertInstanceOf(RefusedContentException.class, failure.getCause());
            assertEquals("A member \"urls\" as in a manifest", refusal.getMessage());
            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    @Test
    void publishesManifestByDigestOnceAndRefusesAnotherOne(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        final var wrong = manifest("{}");
        final var type = "Content-Type: application/vnd.oci.image.index.v1+json";
        try (var server = serving(
                Map.of("/v2/" + BY_DIGEST.path(), file(DOCUMENT, type), "/v2/" + wrong.path(), file(DOCUMENT, type)));
                var repository = repository(server)) {
            final var failure = assertThrows(IOException.class, () -> content(fills, repository, wrong));
            assertInstanceOf(UntrustedContentException.class,
                    failure instanceof FillException ? failure.getCause() : failure);
            assertEquals(Map.of(), index.contents(Optional.empty()));

            for (var i = 0; i < 2; i++) {
                assertEquals(DOCUMENT, content(fills, repository, BY_DIGEST));
            }
            assertEquals(2, server.requests().size());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 503, 404 })
    void refreshesTagAfterItsTimeToLive(final int status, @TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        final var type = "Content-Type: application/vnd.oci.image.index.v1+json";
        final var files = new ConcurrentHashMap<>(Map.of("/v2/" + TAG.path(), file(DOCUMENT, type)));
        try (var server = serving(files); var repository = repository(server)) {
            final var resource = repository.resource(TAG);
            final var source = repository.source(TAG);
            assertEquals(DOCUMENT, TestFills.content(fills, resource, source));

            files.put("/v2/" + TAG.path(), file("{}", type));
            assertEquals(DOCUMENT, TestFills.content(fills, resource, source));
            index.age(resource.key(), Duration.ofSeconds(5 * 60 + 1));
            assertEquals("{}", TestFills.content(fills, resource, source));

            files.put("/v2/" + TAG.path(), status(status));
            index.age(resource.key(), Duration.ofSeconds(5 * 60 + 1));
            if (status == 503) {
                assertEquals("{}", TestFills.content(fills, resource, source));
            } else {
                assertEquals(FillException.Reason.NOT_FOUND, TestFills.refusal(fills, resource, source).reason());
                assertEquals(Map.of(), index.contents(Optional.empty()));
            }
            assertEquals(3, server.requests().size());
        }
    }

    /**
     * A token service that fails lets the stored tag stand in only where the registry's failure would, and no status of
     * it takes the tag away. With a status of 200 its answer, of this many bytes, holds no token or is larger than
     * allowed.
     */
    @ParameterizedTest
    @CsvSource({ "503, true, 0", "429, true, 0", "404, false, 0", "410, false, 0", "401, false, 0", "200, false, 2",
            "200, false, 65537" })
    void keepsStoredTagWhileTheTokenServiceFails(final int status, final boolean standsIn, final int size,
            @TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        final var path = "/token?scope=repository%3Alibrary%2Fapp%3Apull";
        final var answers = new ConcurrentHashMap<>(Map.of(path, file("{\"token\":\"a-token\"}")));
        final var type = "Content-Type: application/vnd.oci.image.index.v1+json";
        // Once withdrawn, the cached token is refused, so a new one is asked for.
        final var withdrawn = new AtomicBoolean();
        try (var tokens = serving(answers);
                var server = TestUpstream.byHead((head, out) -> TestUpstream.send(out,
                        head.contains("Authorization: Bearer a-token\r\n") && !withdrawn.get() ? file(DOCUMENT, type)
                                : TestUpstream.asking("Bearer realm=\"" + tokens.url("localhost", "/token") + "\"")));
                var repository = repository(1000, List.of(withTokenHost(server, "localhost:" + tokens.port())))) {
            final var resource = repository.resource(TAG);
            final var source = repository.source(TAG);
            assertEquals(DOCUMENT, TestFills.content(fills, resource, source));

            answers.put(path, status == 200 ? file("{}" + " ".repeat(size - 2)) : status(status));
            withdrawn.set(true);
            index.age(resource.key(), Duration.ofSeconds(5 * 60 + 1));
            if (standsIn) {
                assertEquals(DOCUMENT, TestFills.content(fills, resource, source));
            } else {
                assertThrows(IOException.class, () -> TestFills.content(fills, resource, source));
            }

            assertEquals(2, tokens.requests().size());
            assertEquals(1, index.contents(Optional.empty()).size());
        }
    }

    private static Upstream withTokenHost(final TestUpstream server, final String tokenHost) {
        final var plain = server.mirrors().getFirst();
        return new Upstream(plain.url(), plain.credentials(), plain.credentialPaths(), plain.allowedHosts(),
                plain.privateAddresses(), plain.authorities(), tokenHost);
    }

    /** The first mirror's 404 is remembered for a minute, one of a later mirror is not. */
    @ParameterizedTest
    @CsvSource({ "404, 1", "503, 4" })
    void remembersOnlyWhatTheFirstMirrorDoesNotHave(final int first, final int requests, @TempDir final Path root)
            throws Exception {
        final var fills = TestFills.open(root);
        try (var server = serving(Map.of("/one/v2/" + TAG.path(), status(first)));
                var repository = repository(1000, server.mirrors("/one/", "/two/"))) {
            for (var i = 0; i < 2; i++) {
                assertEquals(FillException.Reason.NOT_FOUND,
                        TestFills.refusal(fills, repository.resource(TAG), repository.source(TAG)).reason());
            }
            assertEquals(requests, server.requests().size());
        }
    }

    @Test
    void keepsStoredTagAtTheNotFoundOfLaterMirror(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index);
        final var file = file(DOCUMENT, "Content-Type: application/vnd.oci.image.index.v1+json");
        final var files = new ConcurrentHashMap<>(Map.of("/one/v2/" + TAG.path(), file));
        try (var server = serving(files); var repository = repository(1000, server.mirrors("/one/", "/two/"))) {
            assertEquals(DOCUMENT, content(fills, repository, TAG));

            files.put("/one/v2/" + TAG.path(), status(503));
            index.age(repository.resource(TAG).key(), Duration.ofSeconds(5 * 60 + 1));

            assertEquals(DOCUMENT, content(fills, repository, TAG));
            assertEquals(3, server.requests().size());
            assertEquals(1, index.contents(Optional.empty()).size());
        }
    }

    /**
     * The upstream sends the head and the first byte, which decides how the blob is sent, and then nothing. So a
     * refusal can only have come before the download.
     */
    @Test
    void refusesDeniedContentBeforeTheDownload(@TempDir final Path root) throws Exception {
        final var index = new InMemoryCacheIndex();
        final var fills = TestFills.open(root, index, BLOB.digest());
        final var head = TestUpstream.response(200, CONTENT.substring(0, 1), "Content-Length: " + CONTENT.length());
        try (var server = serving(Map.of("/v2/" + BLOB.path(), head)); var repository = repository(server)) {
            final var failure = TestFills.refusal(fills, repository.resource(BLOB), repository.source(BLOB));

            assertEquals(FillException.Reason.DENIED, failure.reason());
            assertEquals(Map.of(), index.contents(Optional.empty()));
        }
    }

    /** Each but the last is a 200 that is refused, so the stored manifest stands in. */
    @ParameterizedTest
    @ValueSource(strings = { "another media type", "no JSON", "a member urls", "403" })
    void keepsStoredTagIfItsRefreshIsRefused(final String answer, @TempDir final Path root) throws Exception {
        final var path = "/v2/" + TAG.path();
        final var type = "Content-Type: application/vnd.oci.image.index.v1+json";
        final var files = new ConcurrentHashMap<>(Map.of(path, file(DOCUMENT, type)));
        final var changed = Map.of(path, switch (answer) {
            case "another media type" -> file("{}", "Content-Type: text/html");
            case "no JSON" -> file("<html>", type);
            case "a member urls" -> file("{\"urls\":[]}", type);
            default -> status(403);
        });
        try (var server = serving(files); var repository = repository(server)) {
            TestFills.assertRefresh(root, repository.resource(TAG), repository.source(TAG), server, files, changed,
                    !"403".equals(answer));
        }
    }
}
