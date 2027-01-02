package de.vptr.nucleus.core.oci;

import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.response;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.upstream.BrokenBodyException;
import de.vptr.nucleus.core.upstream.InterruptedRead;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamClient;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

/** What an OCI repository asks its mirrors for and what it makes of their answers. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class OciRepositoryTest {

    static final String CONTENT = "the content of a layer";
    static final OciFile.Blob BLOB = blob(CONTENT);
    static final String PATH = "/v2/" + BLOB.path();
    private static final String TYPE = "application/vnd.oci.image.layer.v1.tar+gzip";

    private static final List<String> MANIFEST_TYPES = List.of("application/vnd.oci.image.index.v1+json",
            "application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json",
            "application/vnd.docker.distribution.manifest.v2+json");
    private static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";
    static final String DOCUMENT = "{ \"schemaVersion\" : 2, \"layers\": [] }";
    static final OciFile.Manifest TAG = new OciFile.Manifest("library/app", "latest");
    static final OciFile.Manifest BY_DIGEST = manifest(DOCUMENT);
    private static final String TAG_PATH = "/v2/library/app/manifests/latest";

    static OciFile.Manifest manifest(final String document) {
        return new OciFile.Manifest("library/app", blob(document).digest().toString());
    }

    private static String typed(final String document, final String type, final String... more) {
        final var fields = new ArrayList<>(List.of(more));
        fields.add("Content-Type: " + type);
        return file(document, fields.toArray(String[]::new));
    }

    static OciFile.Blob blob(final String content) {
        return new OciFile.Blob("library/app", Digest.sha256Of(content.getBytes(StandardCharsets.US_ASCII)));
    }

    static OciRepository repository(final long largestFile, final List<Upstream> mirrors)
            throws GeneralSecurityException, IOException {
        return new OciRepository(new Repository("oci", Format.OCI, URI.create("https://nucleus.example/"),
                Set.of(Repository.ANONYMOUS), mirrors, Optional.empty(),
                new Freshness(Duration.ofMinutes(5), Duration.ofMinutes(1), false), Set.of(), Optional.empty()),
                largestFile, (host, cause) -> {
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

    @Test
    void cachesManifestByDigestAsContentThatNeverChanges() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var resource = repository.resource(BY_DIGEST);

            assertEquals(BY_DIGEST.path(), resource.key().path());
            assertEquals(Optional.empty(), resource.freshness());
            assertEquals(Verification.VERIFIED, resource.minimum());
        }
    }

    @Test
    void cachesTagAsContentThatCanChange() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var resource = repository.resource(TAG);

            assertEquals("library/app/manifests/latest", resource.key().path());
            assertEquals(Optional.of(new Freshness(Duration.ofMinutes(5), Duration.ofMinutes(1), false)),
                    resource.freshness());
            assertEquals(Verification.UNVERIFIED, resource.minimum());
        }
    }

    /** The upstream's word for a tag's digest arrives with the content, so it is not taken. */
    @Test
    void fetchesTagWithTheFixedAcceptAndAdvertisesNothing() throws Exception {
        final var file = typed(DOCUMENT, MANIFEST_TYPE, "Docker-Content-Digest: " + BLOB.digest());
        try (var server = serving(Map.of("/mirror" + TAG_PATH, file));
                var repository = repository(10_000, server.mirrors("/mirror/"));
                var response = repository.source(TAG).fetch()) {
            assertEquals(Set.of(), response.advertised());
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals(Optional.of(MANIFEST_TYPE), response.contentType());
            assertEquals(Optional.empty(), response.laterMirror());
            assertEquals(DOCUMENT, new String(response.body().readAllBytes(), StandardCharsets.US_ASCII));
            assertEquals(List.of("/mirror" + TAG_PATH), paths(server));
            assertTrue(server.requests().getFirst().contains("Accept: " + String.join(", ", MANIFEST_TYPES) + "\r\n"));
        }
    }

    @Test
    void advertisesTheDigestOfTheManifestsPath() throws Exception {
        try (var server = serving(Map.of("/one/v2/" + BY_DIGEST.path(), status(503), "/two/v2/" + BY_DIGEST.path(),
                typed(DOCUMENT, MANIFEST_TYPE)));
                var repository = repository(1000, server.mirrors("/one/", "/two/"));
                var response = repository.source(BY_DIGEST).fetch()) {
            assertEquals(Set.of(blob(DOCUMENT).digest()), response.advertised());
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals(Optional.empty(), response.laterMirror());
        }
    }

    @Test
    void namesLaterMirrorThatSentTag() throws Exception {
        try (var server =
                serving(Map.of("/one" + TAG_PATH, status(503), "/two" + TAG_PATH, typed(DOCUMENT, MANIFEST_TYPE)));
                var repository = repository(1000, server.mirrors("/one/", "/two/"));
                var response = repository.source(TAG).fetch()) {
            assertEquals(Optional.of("localhost:" + server.port()), response.laterMirror());
            assertEquals(List.of("/one" + TAG_PATH, "/two" + TAG_PATH), paths(server));
        }
    }

    /** An image manifest that embeds {@code {"a":1}} as its configuration. */
    private static final String EMBEDDING = "{\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\","
            + "\"digest\":\"" + blob("{\"a\":1}").digest() + "\",\"size\":7,\"data\":\"eyJhIjoxfQ==\"}}";

    @ParameterizedTest
    @ValueSource(strings = { "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json" })
    void passesTheDigestOfTheEmbeddedConfigurationOn(final String type) throws Exception {
        final var byDigest = manifest(EMBEDDING);
        try (var server =
                serving(Map.of(TAG_PATH, typed(EMBEDDING, type), "/v2/" + byDigest.path(), typed(EMBEDDING, type)));
                var repository = repository(server)) {
            for (final var file : List.of(TAG, byDigest)) {
                try (var response = repository.source(file).fetch()) {
                    assertEquals(Optional.of(blob("{\"a\":1}").digest()), response.embedded());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "application/vnd.oci.image.index.v1+json",
            "application/vnd.docker.distribution.manifest.list.v2+json" })
    void refusesIndexThatEmbedsConfiguration(final String type) throws Exception {
        try (var server = serving(Map.of(TAG_PATH, typed(EMBEDDING, type))); var repository = repository(server)) {
            final var failure = assertThrows(RefusedContentException.class, () -> repository.source(TAG).fetch());

            assertEquals("A member \"data\" other than \"e30=\"",
                    assertInstanceOf(IOException.class, failure.getCause()).getMessage());
        }
    }

    @Test
    void passesNoDigestOnForManifestThatEmbedsNothing() throws Exception {
        try (var server = serving(Map.of(TAG_PATH, typed(DOCUMENT, MANIFEST_TYPE)));
                var repository = repository(server);
                var response = repository.source(TAG).fetch()) {
            assertEquals(Optional.empty(), response.embedded());
        }
    }

    private static Stream<Arguments> manifestTypes() {
        return MANIFEST_TYPES.stream().flatMap(
                type -> Stream.of(type, type.toUpperCase(Locale.ROOT), type + "; charset=utf-8", type + " ;a=b")
                        .map(sent -> Arguments.of(sent, type)));
    }

    @ParameterizedTest
    @MethodSource("manifestTypes")
    void passesServedMediaTypeOnAsItIsNamed(final String sent, final String type) throws Exception {
        try (var server = serving(Map.of(TAG_PATH, typed(DOCUMENT, sent)));
                var repository = repository(server);
                var response = repository.source(TAG).fetch()) {
            assertEquals(Optional.of(type), response.contentType());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = { "", "application/json", "text/html", "application/vnd.docker.distribution.manifest.v1+json",
                    "application/vnd.docker.distribution.manifest.v1+prettyjws",
                    "application/vnd.oci.image.manifest.v1", "; application/vnd.oci.image.manifest.v1+json" })
    void refusesAnotherMediaType(final String type) throws Exception {
        final var answer = type.isEmpty() ? file(DOCUMENT) : typed(DOCUMENT, type);
        try (var server = serving(Map.of(TAG_PATH, answer)); var repository = repository(server)) {
            final var failure = assertThrows(RefusedContentException.class, () -> repository.source(TAG).fetch());

            assertEquals("localhost:" + server.port() + ": not the media type of a manifest", failure.getMessage());
        }
    }

    /** The body never ends, so that the server only gets past it once the connection is gone. */
    @ParameterizedTest
    @CsvSource({ "true, application/octet-stream, gzip, Content-Encoding",
            "false, application/vnd.oci.image.manifest.v1+json, gzip, Content-Encoding",
            "false, text/html, identity, not the media type of a manifest" })
    void closesTheAnswerThatItRefuses(final boolean blob, final String type, final String encoding, final String reason)
            throws Exception {
        final var gone = new CountDownLatch(1);
        try (var server = TestUpstream.byHead((head, out) -> {
            try {
                TestUpstream.trickle(out, TestUpstream.response(200, "", "Content-Length: 1000",
                        "Content-Type: " + type, "Content-Encoding: " + encoding), "<", Duration.ofMillis(50));
            } finally {
                gone.countDown();
            }
        }); var repository = repository(server)) {
            final var refusal = assertThrows(IOException.class, () -> repository.source(blob ? BLOB : TAG).fetch());

            assertTrue(refusal.toString().contains(reason), refusal.toString());
            assertTrue(gone.await(10, TimeUnit.SECONDS), "the connection is still open");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = { "{ | RefusedDocumentException: JSON that is not well-formed",
                    "[] | RefusedContentException: The document is not a JSON object",
                    "{\"urls\":[]} | RefusedContentException: A member \"urls\"",
                    "{\"data\":\"W10=\"} | RefusedContentException: A member \"data\" other than \"e30=\"" })
    void refusesDocumentThatIsNoServedManifest(final String document, final String reason) throws Exception {
        try (var server = serving(Map.of(TAG_PATH, typed(document, MANIFEST_TYPE)));
                var repository = repository(server)) {
            final var failure = assertThrows(RefusedContentException.class, () -> repository.source(TAG).fetch());

            assertEquals("localhost:" + server.port() + ": not a manifest that is served", failure.getMessage());
            final var cause = assertInstanceOf(IOException.class, failure.getCause());
            assertEquals(reason, cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    @ParameterizedTest
    @CsvSource({ "404, false", "410, false", "404, true" })
    void findsNoManifest(final int status, final boolean later) throws Exception {
        try (var server =
                serving(Map.of("/one" + TAG_PATH, status(later ? 503 : status), "/two" + TAG_PATH, status(status)));
                var repository = repository(1000, server.mirrors("/one/", "/two/"))) {
            final var failure = assertThrows(FillException.class, () -> repository.source(TAG).fetch());

            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            assertEquals("localhost:" + server.port() + ": status " + status, failure.getMessage());
            assertEquals(later ? 2 : 1, server.requests().size());
        }
    }

    @Test
    void failsAtManifestWith401WithoutChallenge() throws Exception {
        try (var server = serving(Map.of("/one" + TAG_PATH, status(401), "/two" + TAG_PATH, status(404)));
                var repository = repository(1000, server.mirrors("/one/", "/two/"))) {
            final var failure = assertThrows(IOException.class, () -> repository.source(TAG).fetch());

            assertEquals(IOException.class, failure.getClass());
            assertEquals("localhost:" + server.port() + ": status 401", failure.getMessage());
            assertEquals(List.of("/one" + TAG_PATH), paths(server));
        }
    }

    /** Whatever image and action the registry's challenge names. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void asksForTokenThatOnlyPullsTheImageOfTheFile(final boolean blob) throws Exception {
        final var realm = new AtomicReference<String>();
        try (var server = TestUpstream.byHead((head, out) -> {
            final var path = TestUpstream.requested(head);
            final var content = blob ? file(CONTENT) : typed(DOCUMENT, MANIFEST_TYPE);
            TestUpstream.send(out, path.startsWith("/token") ? file("{\"token\":\"a-token\"}")
                    : head.contains("Authorization: Bearer a-token\r\n") ? content
                    : TestUpstream.asking("Bearer realm=\"" + realm.get() + "\",scope=\"repository:other:push,pull\""));
        }); var repository = repository(server)) {
            realm.set(server.url("localhost", "/token").toString());

            repository.source(blob ? BLOB : TAG).fetch().close();

            final var path = blob ? PATH : TAG_PATH;
            assertEquals(List.of(path, "/token?scope=repository%3Alibrary%2Fapp%3Apull", path), paths(server));
        }
    }

    @Test
    void passesOnThatNoMirrorHasTheManifestAtHand() throws Exception {
        try (var server = serving(Map.of(TAG_PATH, status(503))); var repository = repository(server)) {
            assertThrows(UpstreamUnavailableException.class, () -> repository.source(TAG).fetch());
        }
    }

    @Test
    void passesBrokenManifestOn() throws Exception {
        try (var server = TestUpstream.byHead((head, out) -> {
            TestUpstream.send(out,
                    TestUpstream.response(200, "{", "Content-Length: 40", "Content-Type: " + MANIFEST_TYPE));
            out.close();
        }); var repository = repository(server)) {
            assertThrows(BrokenBodyException.class, () -> repository.source(TAG).fetch());
        }
    }

    @Test
    void refusesManifestAboveTheLargestFile() throws Exception {
        try (var server = serving(Map.of(TAG_PATH, typed(DOCUMENT, MANIFEST_TYPE)))) {
            try (var repository = repository(DOCUMENT.length(), server.mirrors());
                    var response = repository.source(TAG).fetch()) {
                assertEquals(DOCUMENT, new String(response.body().readAllBytes(), StandardCharsets.US_ASCII));
            }
            try (var repository = repository(DOCUMENT.length() - 1, server.mirrors())) {
                assertThrows(IOException.class, () -> repository.source(TAG).fetch());
            }
        }
    }

    /** Whatever the repository's largest file: a manifest is read whole before the fill can watch it. */
    @Test
    void refusesManifestAboveSmallBody() throws Exception {
        final var largest = "{}" + " ".repeat(UpstreamClient.SMALL_BODY - 2);
        try (var server = serving(Map.of(TAG_PATH, typed(largest, MANIFEST_TYPE), "/v2/" + BY_DIGEST.path(),
                typed(largest + " ", MANIFEST_TYPE)));
                var repository = repository(2L * UpstreamClient.SMALL_BODY, server.mirrors())) {
            try (var response = repository.source(TAG).fetch()) {
                assertEquals(largest.length(), response.body().readAllBytes().length);
            }
            assertThrows(IOException.class, () -> repository.source(BY_DIGEST).fetch());
        }
    }

    @Test
    void interruptWhileReadingManifestEndsTheRequest() throws Exception {
        try (var server = TestUpstream.byHead((head, out) -> {
            // The start of a document and no more. The server goes on to read from the connection, and so sees the
            // client close it.
            TestUpstream.send(out,
                    TestUpstream.response(200, "{", "Content-Length: 40", "Content-Type: " + MANIFEST_TYPE));
        }); var repository = repository(server)) {
            final var read = new InterruptedRead(() -> repository.source(TAG).fetch().close());

            read.awaitFrame(frame -> "readAllBytes".equals(frame.getMethodName()));
            read.interrupt();

            assertTimeoutPreemptively(Duration.ofSeconds(5), server::awaitClosed);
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
    void refusesBlobThatHidesManifestWhenItsBodyIsRead() throws Exception {
        final var hidden = "{\"layers\":[{\"urls\":[\"https://example.org/layer\"]}]}";
        final var blob = blob(hidden);
        try (var server = serving(Map.of("/v2/" + blob.path(), file(hidden)));
                var repository = repository(server);
                var response = repository.source(blob).fetch()) {
            // So nothing is sent before all of it was read.
            assertEquals(OptionalLong.empty(), response.length());
            final var refusal = assertThrows(RefusedContentException.class, () -> response.body().readAllBytes());

            assertEquals("A member \"urls\" as in a manifest", refusal.getMessage());
        }
    }

    @Test
    void followsRedirectToAllowedHostsOnly() throws Exception {
        try (var cdn = serving(Map.of("/file", file(CONTENT)));
                var server = serving(Map.of(PATH,
                        response(307, "", "Location: " + cdn.url("localhost", "/file"), "Content-Length: 0")))) {
            final var plain = server.mirrors().getFirst();
            final var allowing = new Upstream(plain.url(), plain.credentials(), plain.credentialPaths(),
                    Set.of("localhost:" + cdn.port()), plain.privateAddresses(), plain.authorities(),
                    plain.tokenHost());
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

    /** A 401 without a challenge, or a 403, is no word about the blob. */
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
