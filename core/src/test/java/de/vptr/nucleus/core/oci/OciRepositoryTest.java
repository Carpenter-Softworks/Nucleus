package de.vptr.nucleus.core.oci;

import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.response;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

/** What an OCI repository asks its mirrors for and what it makes of their answers. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class OciRepositoryTest {

    static final String CONTENT = "the content of a layer";
    static final OciFile.Blob BLOB = blob(CONTENT);
    static final String PATH = "/v2/" + BLOB.path();
    private static final String TYPE = "application/vnd.oci.image.layer.v1.tar+gzip";

    static OciFile.Blob blob(final String content) {
        return new OciFile.Blob("library/app", Digest.sha256Of(content.getBytes(StandardCharsets.US_ASCII)));
    }

    static OciRepository repository(final long largestFile, final List<Upstream> mirrors)
            throws GeneralSecurityException, IOException {
        return new OciRepository(new Repository("oci", Format.OCI, URI.create("https://nucleus.example/"),
                Set.of(Repository.ANONYMOUS), mirrors, Optional.empty(),
                new Freshness(Duration.ofMinutes(5), Duration.ofMinutes(1), false), Set.of()), largestFile,
                (host, cause) -> {
                }, Duration.ofMinutes(1));
    }

    static OciRepository repository(final TestUpstream server) throws GeneralSecurityException, IOException {
        return repository(10_000, server.mirrors());
    }

    private static List<String> paths(final TestUpstream server) {
        return server.requests().stream().map(TestUpstream::requested).toList();
    }

    private static String text(final OciRepository repository, final OciFile file) throws IOException {
        try (var answer = repository.source(file).fetch()) {
            return new String(answer.body().readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    private static <T extends IOException> T assertFails(final Class<T> type, final String message,
            final TestUpstream server, final OciRepository repository) {
        final var failure = assertThrows(type, () -> repository.source(BLOB).fetch());
        assertEquals("localhost:" + server.port() + message, failure.getMessage());
        return failure;
    }

    @Test
    void cachesBlobAsContentThatNeverChanges() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var resource = repository.resource(BLOB);

            assertEquals("oci", resource.key().repository());
            assertEquals(BLOB.path(), resource.key().path());
            assertEquals(Optional.empty(), resource.freshness());
            assertEquals(Verification.VERIFIED, resource.minimum());
        }
    }

    /** Below the path of the mirror's URL. */
    @Test
    void fetchesBlobAndAdvertisesTheDigestOfItsPath() throws Exception {
        try (var server = serving(Map.of("/mirror" + PATH, file(CONTENT, "Content-Type: " + TYPE)));
                var repository = repository(10_000, server.mirrors("/mirror/"));
                var response = repository.source(BLOB).fetch()) {
            assertEquals(Set.of(BLOB.digest()), response.advertised());
            assertEquals(OptionalLong.of(CONTENT.length()), response.length());
            assertEquals(Optional.of(TYPE), response.contentType());
            assertEquals(Optional.empty(), response.laterMirror());
            assertEquals(CONTENT, new String(response.body().readAllBytes(), StandardCharsets.US_ASCII));
            assertEquals(List.of("/mirror" + PATH), paths(server));
            assertTrue(server.requests().getFirst().contains("Accept: */*\r\n"));
        }
    }

    @Test
    void followsRedirectToAllowedHostsOnly() throws Exception {
        try (var cdn = serving(Map.of("/file", file(CONTENT)));
                var server = serving(Map.of(PATH,
                        response(307, "", "Location: " + cdn.url("localhost", "/file"), "Content-Length: 0")))) {
            final var plain = server.mirrors().getFirst();
            final var allowing = new Upstream(plain.url(), plain.credentials(), plain.credentialPaths(),
                    Set.of("localhost:" + cdn.port()), plain.privateAddresses(), plain.authorities());
            try (var repository = repository(10_000, List.of(allowing))) {
                assertEquals(CONTENT, text(repository, BLOB));
            }
            assertEquals(List.of("/file"), paths(cdn));

            try (var repository = repository(10_000, List.of(plain))) {
                assertThrows(IOException.class, () -> repository.source(BLOB).fetch());
            }
            assertEquals(List.of("/file"), paths(cdn));
        }
    }

    @ParameterizedTest
    @CsvSource({ "404, false", "410, false", "404, true" })
    void findsNoBlob(final int status, final boolean later) throws Exception {
        try (var server = serving(Map.of("/one" + PATH, status(later ? 503 : status), "/two" + PATH, status(status)));
                var repository = repository(1000, server.mirrors("/one/", "/two/"))) {
            final var failure = assertFails(FillException.class, ": status " + status, server, repository);

            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            assertEquals(later ? List.of("/one" + PATH, "/two" + PATH) : List.of("/one" + PATH), paths(server));
        }
    }

    /** A registry that wants a token says so with a 401, which is no word about the blob. */
    @ParameterizedTest
    @ValueSource(ints = { 401, 403 })
    void failsAtAnotherStatus(final int status) throws Exception {
        try (var server = serving(Map.of("/one" + PATH, status(status), "/two" + PATH, file(CONTENT)));
                var repository = repository(1000, server.mirrors("/one/", "/two/"))) {
            final var failure = assertFails(IOException.class, ": status " + status, server, repository);

            assertEquals(IOException.class, failure.getClass());
            assertEquals(List.of("/one" + PATH), paths(server));
        }
    }

    @Test
    void asksTheNextMirrorIfOneIsUnavailable() throws Exception {
        try (var server = serving(Map.of("/one" + PATH, status(503), "/two" + PATH, file(CONTENT)));
                var repository = repository(1000, server.mirrors("/one/", "/two/"))) {
            assertEquals(CONTENT, text(repository, BLOB));
            assertEquals(List.of("/one" + PATH, "/two" + PATH), paths(server));
        }
    }

    @Test
    void passesOnThatNoMirrorIsAvailable() throws Exception {
        try (var server = serving(Map.of(PATH, status(503))); var repository = repository(server)) {
            assertThrows(UpstreamUnavailableException.class, () -> repository.source(BLOB).fetch());
        }
    }

    @Test
    void refusesBlobAboveTheLargestFile() throws Exception {
        try (var server = serving(Map.of(PATH, file(CONTENT)))) {
            try (var repository = repository(CONTENT.length(), server.mirrors())) {
                assertEquals(CONTENT, text(repository, BLOB));
            }
            try (var repository = repository(CONTENT.length() - 1, server.mirrors())) {
                assertThrows(IOException.class, () -> text(repository, BLOB));
            }
        }
    }
}
