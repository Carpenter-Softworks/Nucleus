package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.OciEndpointTest.DENIED;
import static de.vptr.nucleus.app.OciEndpointTest.assertDeniedDocuments;
import static de.vptr.nucleus.app.OciEndpointTest.assertDocument;
import static de.vptr.nucleus.app.OciEndpointTest.assertHeadOfRefusal;
import static de.vptr.nucleus.app.OciEndpointTest.digest;
import static de.vptr.nucleus.app.OciEndpointTest.error;
import static de.vptr.nucleus.app.OciEndpointTest.headers;
import static de.vptr.nucleus.app.OciEndpointTest.image;
import static de.vptr.nucleus.app.RepositoryUpstream.OCI;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.fill.Capture;
import de.vptr.nucleus.app.fill.WireClient;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/** The manifests of the OCI registry, by tag and by digest, from the request to the upstream and back. */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class OciManifestEndpointTest extends RepositoryTests {

    private static final String MANIFEST_UNKNOWN = error("MANIFEST_UNKNOWN", "manifest unknown");
    private static final String INDEX = "application/vnd.oci.image.index.v1+json";
    private static final String IMAGE = "application/vnd.oci.image.manifest.v1+json";
    /** Spaced and ordered as no writer of nucleus would, so that a document that was written anew would differ. */
    private static final byte[] MANIFEST =
            ("{ \"manifests\" :[ ],\n\t\"schemaVersion\":2,  \"mediaType\": \"" + INDEX + "\"}\n").getBytes(US_ASCII);
    private static final byte[] OTHER = "other content".getBytes(US_ASCII);

    /**
     * The bytes and the type as the upstream sent them, and the digest of the bytes, whether the manifest was stored
     * before the request or not.
     */
    @ParameterizedTest
    @CsvSource({ "/v2/, /oci-root/v2/, true", "/v2/, /oci-root/v2/, false", "/v2/open/, /oci-open/v2/, true",
            "/v2/open/, /oci-open/v2/, false" })
    void servesManifests(final String repository, final String mirror, final boolean byTag) throws IOException {
        final var path = image() + "/manifests/" + (byTag ? "1.0" : digest(MANIFEST));
        this.upstream.publish(mirror + path, MANIFEST, INDEX);
        final var client = this.connect(OCI);
        client.request("GET", repository + path);
        assertManifest(MANIFEST, INDEX, client.response());
        assertEquals(List.of(mirror + path), this.upstream.paths());
        this.upstream.forgetRequests();

        client.request("GET", repository + path);
        assertManifest(MANIFEST, INDEX, client.response());
        client.request("HEAD", repository + path);
        final var head = client.head();
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals(manifestHeaders(MANIFEST, INDEX), head.headers());

        client.request("GET", repository + path, "Range: bytes=2-11");
        final var part = client.response();
        assertEquals("HTTP/1.1 206 Partial Content", part.status());
        final var partHeaders = manifestHeaders(MANIFEST, INDEX);
        partHeaders.put("content-length", "10");
        partHeaders.put("content-range", "bytes 2-11/" + MANIFEST.length);
        assertEquals(partHeaders, part.headers());
        assertEquals(new String(MANIFEST, 2, 10, US_ASCII), part.body());

        client.request("GET", repository + path, "If-None-Match: " + Capture.tag(MANIFEST));
        final var unchanged = client.head();
        assertEquals("HTTP/1.1 304 Not Modified", unchanged.status());
        assertEquals(Capture.ofContent(Map.of("etag", Capture.tag(MANIFEST), "content-type", INDEX,
                "docker-content-digest", digest(MANIFEST))), unchanged.headers());
        assertEquals(List.of(), this.upstream.paths());
        assertEquals(List.of(), this.log.entries());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void fetchesManifestForHead(final boolean byTag) throws IOException {
        final var path = image() + "/manifests/" + (byTag ? "latest" : digest(MANIFEST));
        this.upstream.publish("/oci-root/v2/" + path, MANIFEST, INDEX);
        final var client = this.connect(OCI);
        client.request("HEAD", "/v2/" + path);
        final var head = client.head();
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals(manifestHeaders(MANIFEST, INDEX), head.headers());
        assertEquals(List.of("/oci-root/v2/" + path), this.upstream.paths());
    }

    /** One representation, whatever a client accepts. */
    @Test
    void asksOnceWithItsOwnAccept() throws IOException {
        final var path = image() + "/manifests/latest";
        this.upstream.publish("/oci-root/v2/" + path, MANIFEST, INDEX);
        final var client = this.connect(OCI);
        for (final var accept : List.of("application/vnd.docker.distribution.manifest.v2+json", "*/*")) {
            client.request("GET", "/v2/" + path, "Accept: " + accept);
            assertManifest(MANIFEST, INDEX, client.response());
        }
        assertEquals(List.of("/oci-root/v2/" + path), this.upstream.paths());
        assertEquals(
                String.join(", ", INDEX, "application/vnd.oci.image.manifest.v1+json",
                        "application/vnd.docker.distribution.manifest.list.v2+json",
                        "application/vnd.docker.distribution.manifest.v2+json"),
                this.upstream.requests().getFirst().headers().getFirst("Accept"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = { "No content | application/json | {}",
            "No content | text/html | <html><body>Sign in</body></html>",
            "Security event, no content | application/vnd.oci.image.manifest.v1+json | {}<html></html>",
            "No content | application/vnd.oci.image.manifest.v1+json | {\"layers\":[{\"urls\":[\"https://example.org/l\"]}]}",
            "No content | application/vnd.oci.image.index.v1+json | {\"manifests\":[{\"size\":2,\"data\":\"W10=\"}]}" })
    void refusesWhatIsNoManifest(final String event, final String type, final String document)
            throws IOException, SQLException {
        final var path = image() + "/manifests/latest";
        this.upstream.publish("/oci-root/v2/" + path, document.getBytes(US_ASCII), type);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        final var response = client.response();
        assertEquals("HTTP/1.1 502 Bad Gateway", response.status());
        assertEquals(REFUSED, response.headers());
        assertEquals("", response.body());
        this.awaitLine("WARN " + event + ": ");
        assertEquals(List.of(), this.cached());
    }

    @Test
    void refusesManifestWithAnotherDigest() throws IOException, SQLException {
        final var path = image() + "/manifests/" + digest(OTHER);
        this.upstream.publish("/oci-root/v2/" + path, MANIFEST, INDEX);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        final var response = client.response();
        assertEquals("HTTP/1.1 502 Bad Gateway", response.status());
        assertEquals(REFUSED, response.headers());
        this.awaitLine("WARN Security event");
        assertEquals(List.of(), this.cached());
    }

    @Test
    void servesTagThatChangedAfterItsTimeToLive() throws IOException, SQLException {
        final var path = image() + "/manifests/latest";
        final var client = this.storeTag(path);

        final var changed = "{\"schemaVersion\":2}".getBytes(US_ASCII);
        final var type = "application/vnd.docker.distribution.manifest.v2+json";
        this.upstream.publish("/oci-root/v2/" + path, changed, type);
        client.request("GET", "/v2/" + path);
        assertManifest(MANIFEST, INDEX, client.response());
        this.expireEntry();
        client.request("GET", "/v2/" + path, "If-None-Match: " + Capture.tag(MANIFEST));
        assertManifest(changed, type, client.response());
    }

    @Test
    void servesStoredTagWhoseNewManifestIsRefused() throws IOException, SQLException {
        final var path = image() + "/manifests/latest";
        final var client = this.storeTag(path);

        this.upstream.publish("/oci-root/v2/" + path, "{}<html></html>".getBytes(US_ASCII), INDEX);
        this.expireEntry();
        client.request("GET", "/v2/" + path);
        assertManifest(MANIFEST, INDEX, client.response());
        this.awaitLine("WARN Security event, refresh refused, serving the copy of ");
    }

    /** Its own repository: an upstream that was not reached pauses the refreshes of the whole repository. */
    @Test
    void servesStoredTagWhileTheUpstreamIsUnavailable() throws IOException, SQLException {
        final var path = image() + "/manifests/latest";
        this.upstream.publish("/oci-open/v2/" + path, MANIFEST, INDEX);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/open/" + path);
        assertManifest(MANIFEST, INDEX, client.response());

        this.upstream.refuse("/oci-open/v2/" + path, 503);
        this.upstream.forgetRequests();
        this.expireEntry();
        client.request("GET", "/v2/open/" + path);
        assertManifest(MANIFEST, INDEX, client.response());
        assertEquals(List.of("/oci-open/v2/" + path), this.upstream.paths());
    }

    @ParameterizedTest
    @CsvSource({ "404, 404 Not Found", "401, 502 Bad Gateway" })
    void stopsServingStaleTagThatTheUpstreamRefuses(final int upstreamStatus, final String status)
            throws IOException, SQLException {
        final var path = image() + "/manifests/latest";
        final var client = this.storeTag(path);

        this.upstream.refuse("/oci-root/v2/" + path, upstreamStatus);
        this.expireEntry();
        client.request("GET", "/v2/" + path);
        final var response = client.response();
        assertEquals("HTTP/1.1 " + status, response.status());
        assertEquals(upstreamStatus == 404 ? MANIFEST_UNKNOWN : "", response.body());
        if (upstreamStatus == 401) {
            this.awaitLine("WARN No content");
        }
        assertEquals(upstreamStatus == 404 ? 0 : 1, this.cached().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void saysThatManifestIsUnknown(final boolean byTag) throws IOException {
        final var path = image() + "/manifests/" + (byTag ? "latest" : digest(OTHER));
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        assertDocument("404 Not Found", MANIFEST_UNKNOWN, client.response());
        assertEquals(List.of("/oci-root/v2/" + path), this.upstream.paths());
        client.request("HEAD", "/v2/" + path);
        assertHeadOfRefusal("404 Not Found", client.head());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/v2/", "/v2/open/" })
    void refusesDeniedTagAndAsksNoUpstream(final String repository) throws IOException {
        final var plain = repository + "tagged/manifests/1.0";
        assertDeniedDocuments(this,
                List.of(plain, plain.replace("/v2/", "/%762/"), plain.replace("tagged", "t%61gged"),
                        repository + "tagged/manifests/%31.0", repository + "tagged/manifests/1%2E0", plain + "?ns=x",
                        repository + "banned/manifests/latest"));
    }

    @Test
    void servesTagBesideTheDeniedOne() throws IOException {
        final var path = "tagged/manifests/1.0.1";
        this.upstream.publish("/oci-root/v2/" + path, MANIFEST, INDEX);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        assertManifest(MANIFEST, INDEX, client.response());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void refusesManifestWithDeniedDigest(final boolean byTag) throws IOException, SQLException {
        final var path = image() + "/manifests/" + (byTag ? "latest" : digest(RepositoryUpstream.DENIED_MANIFEST));
        this.upstream.publish("/oci-root/v2/" + path, RepositoryUpstream.DENIED_MANIFEST, INDEX);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        assertDocument("403 Forbidden", DENIED, client.response());
        if (byTag) { // the first case: a rule is logged once an hour
            this.awaitLine("WARN Security event");
        }
        assertEquals(List.of(), this.cached());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void refusesManifestThatEmbedsDeniedConfiguration(final boolean byTag) throws IOException, SQLException {
        final var manifest = embedding(RepositoryUpstream.DENIED_CONFIGURATION);
        final var path = image() + "/manifests/" + (byTag ? "latest" : digest(manifest));
        this.upstream.publish("/oci-root/v2/" + path, manifest, IMAGE);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        assertDocument("403 Forbidden", DENIED, client.response());
        assertEquals(List.of(), this.cached());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void servesManifestThatEmbedsItsConfiguration(final boolean byTag) throws IOException {
        final var manifest = embedding(OTHER);
        final var path = image() + "/manifests/" + (byTag ? "latest" : digest(manifest));
        this.upstream.publish("/oci-root/v2/" + path, manifest, IMAGE);
        final var client = this.connect(OCI);
        for (var request = 0; request < 2; request++) {
            client.request("GET", "/v2/" + path);
            assertManifest(manifest, IMAGE, client.response());
        }
        assertEquals(List.of("/oci-root/v2/" + path), this.upstream.paths());
    }

    /** An image manifest that embeds this as its configuration. */
    private static byte[] embedding(final byte[] configuration) {
        return "{\"config\":{\"mediaType\":\"%s\",\"digest\":\"%s\",\"size\":%d,\"data\":\"%s\"},\"layers\":[]}"
                .formatted("application/vnd.oci.image.config.v1+json", digest(configuration), configuration.length,
                        Base64.getEncoder().encodeToString(configuration))
                .getBytes(US_ASCII);
    }

    /** Publishes {@link #MANIFEST} at this path of the {@code /v2/} mirror and has a client fetch it into the store. */
    private WireClient storeTag(final String path) throws IOException {
        this.upstream.publish("/oci-root/v2/" + path, MANIFEST, INDEX);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        assertManifest(MANIFEST, INDEX, client.response());
        return client;
    }

    /** Makes the one stored entry older than the default time to live, so that it is stale. */
    private void expireEntry() throws SQLException {
        try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
            assertEquals(1,
                    statement.executeUpdate("UPDATE cache_entry SET fetched_at = fetched_at - INTERVAL '11 minutes'"));
        }
    }

    private static Map<String, String> manifestHeaders(final byte[] manifest, final String type) {
        final var headers = headers(manifest);
        headers.put("content-type", type);
        return headers;
    }

    private static void assertManifest(final byte[] manifest, final String type, final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(manifestHeaders(manifest, type), response.headers());
        assertEquals(new String(manifest, ISO_8859_1), response.body());
    }
}
