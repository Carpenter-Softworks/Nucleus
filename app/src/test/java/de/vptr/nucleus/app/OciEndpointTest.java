package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.RepositoryUpstream.DENIED_BLOB;
import static de.vptr.nucleus.app.RepositoryUpstream.OCI;
import static de.vptr.nucleus.app.RepositoryUpstream.OCI_MIXED;
import static de.vptr.nucleus.app.RepositoryUpstream.OCI_PRIVATE;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.fill.Capture;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/** The OCI registry from the request to the upstream and back: blobs, error documents and {@code /v2/}. */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class OciEndpointTest extends RepositoryTests {

    private static final byte[] CONTENT = "nucleus ".repeat(128).getBytes(US_ASCII);
    private static final String TYPE = "application/octet-stream";
    private static final String UNAUTHORIZED = error("UNAUTHORIZED", "authentication required");
    static final String DENIED = error("DENIED", "requested access to the resource is denied");
    private static final String BLOB_UNKNOWN = error("BLOB_UNKNOWN", "blob unknown to registry");
    private static final String NAME_UNKNOWN = error("NAME_UNKNOWN", "repository name not known to registry");

    /** 64 of them: twice this and one more is a tag too long by one. */
    private static final String LETTERS = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @ParameterizedTest
    @CsvSource({ "/v2/, /oci-root/v2/", "/v2/open/, /oci-open/v2/" })
    void servesBlobs(final String repository, final String mirror) throws IOException {
        final var path = path(CONTENT);
        this.upstream.publish(mirror + path, CONTENT, TYPE);
        final var client = this.connect(OCI);
        client.request("GET", repository + path);
        assertBlob(CONTENT, client.response());
        assertEquals(List.of(mirror + path), this.upstream.paths());
        this.upstream.forgetRequests();

        client.request("GET", repository + path);
        assertBlob(CONTENT, client.response());
        client.request("HEAD", repository + path);
        final var head = client.head();
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals(headers(CONTENT), head.headers());

        client.request("GET", repository + path, "Range: bytes=10-19");
        final var part = client.response();
        assertEquals("HTTP/1.1 206 Partial Content", part.status());
        final var partHeaders = headers(CONTENT);
        partHeaders.put("content-length", "10");
        partHeaders.put("content-range", "bytes 10-19/" + CONTENT.length);
        assertEquals(partHeaders, part.headers());
        assertEquals(new String(CONTENT, 10, 10, US_ASCII), part.body());

        client.request("GET", repository + path, "If-None-Match: " + Capture.tag(CONTENT));
        final var unchanged = client.head();
        assertEquals("HTTP/1.1 304 Not Modified", unchanged.status());
        assertEquals(Capture.ofContent(
                Map.of("etag", Capture.tag(CONTENT), "content-type", TYPE, "docker-content-digest", digest(CONTENT))),
                unchanged.headers());
        assertEquals(List.of(), this.upstream.paths());
        assertEquals(List.of(), this.log.entries());
    }

    /** Not the SHA-256 that nucleus computes of what it stores. */
    @Test
    void namesTheDigestThatTheBlobWasAskedBy() throws IOException {
        final var digest = Digest
                .ofBytes(DigestAlgorithm.SHA512, DigestAlgorithm.SHA512.newMessageDigest().digest(CONTENT)).toString();
        final var path = image() + "/blobs/" + digest;
        this.upstream.publish("/oci-root/v2/" + path, CONTENT, TYPE);
        final var expected = headers(CONTENT);
        expected.put("docker-content-digest", digest);
        final var client = this.connect(OCI);
        for (var i = 0; i < 2; i++) {
            client.request("GET", "/v2/" + path);
            final var response = client.response();
            assertEquals("HTTP/1.1 200 OK", response.status());
            assertEquals(expected, response.headers());
            assertEquals(new String(CONTENT, US_ASCII), response.body());
        }
        client.request("HEAD", "/v2/" + path);
        final var head = client.head();
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals(expected, head.headers());
        assertEquals(List.of("/oci-root/v2/" + path), this.upstream.paths());
    }

    /** The upstream holds back the last byte, so the digest of the content cannot be known yet. */
    @Test
    void namesTheDigestWhileTheBlobArrives() throws IOException {
        final var content = randomBytes(200 * 1024);
        final var path = path(content);
        final var release = this.upstream.publishHeldBack("/oci-root/v2/" + path, content);
        final var client = this.connect(OCI);
        try {
            client.request("GET", "/v2/" + path);
            assertUnverifiedHead(content, client.head());
        } finally {
            release.countDown();
        }
        assertEquals(new String(content, ISO_8859_1), client.receive(content.length).body());
    }

    @Test
    void answersHeadThatMissesLargeBlob() throws IOException {
        final var content = randomBytes(100 * 1024);
        final var path = path(content);
        this.upstream.publish("/oci-root/v2/" + path, content, TYPE);
        final var client = this.connect(OCI);
        client.request("HEAD", "/v2/" + path);
        assertUnverifiedHead(content, client.head());
    }

    @Test
    void refusesSmallBlobWithAnotherDigest() throws IOException {
        final var path = path(CONTENT);
        this.upstream.publish("/oci-root/v2/" + path, randomBytes(CONTENT.length));
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        final var response = client.response();
        assertEquals("HTTP/1.1 502 Bad Gateway", response.status());
        assertEquals(REFUSED, response.headers());
        this.awaitLine("WARN Security event");
    }

    @Test
    void breaksOffLargeBlobWithAnotherDigest() throws IOException {
        final var content = randomBytes(200 * 1024);
        final var path = path(content);
        final var release = this.upstream.publishHeldBack("/oci-root/v2/" + path, randomBytes(200 * 1024 + 1));
        final var client = this.connect(OCI);
        try {
            client.request("GET", "/v2/" + path);
            assertEquals("HTTP/1.1 200 OK", client.head().status());
        } finally {
            release.countDown();
        }
        client.untilClosed().assertCutOff();
        this.awaitLine("WARN Security event");

        this.upstream.refuse("/oci-root/v2/" + path, 503);
        this.upstream.forgetRequests();
        final var next = this.connect(OCI);
        next.request("GET", "/v2/" + path);
        assertEquals("HTTP/1.1 502 Bad Gateway", next.response().status());
        this.awaitLine("WARN No content");
        assertEquals(List.of("/oci-root/v2/" + path), this.upstream.paths());
    }

    /** A denied image, an image below a denied name and a denied blob, in each spelling that is accepted. */
    @ParameterizedTest
    @CsvSource({ "/v2/, banned", "/v2/, walled/nested/app", "/v2/, shared", "/v2/open/, banned",
            "/v2/open/, walled/nested/app", "/v2/open/, shared" })
    void refusesDeniedPathAndAsksNoUpstream(final String repository, final String name) throws IOException {
        final var digest = "shared".equals(name) ? DENIED_BLOB : digest(CONTENT);
        final var plain = repository + name + "/blobs/" + digest;
        assertDeniedDocuments(this,
                List.of(plain, plain.replace("sha256:", "sha256%3A"), plain.replace("/v2/", "/%762/"),
                        repository + name.replaceFirst("a", "%61") + "/blobs/" + digest, plain + "?ns=x"));
    }

    @Test
    void servesAnotherBlobOfImageWithDeniedBlob() throws IOException {
        this.upstream.publish("/oci-root/v2/shared/blobs/" + digest(CONTENT), CONTENT, TYPE);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/shared/blobs/" + digest(CONTENT));
        assertBlob(CONTENT, client.response());
    }

    @Test
    void saysThatBlobIsUnknown() throws IOException {
        final var path = path(CONTENT);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        assertDocument("404 Not Found", BLOB_UNKNOWN, client.response());
        assertEquals(List.of("/oci-root/v2/" + path), this.upstream.paths());
        client.request("HEAD", "/v2/" + path);
        assertHeadOfRefusal("404 Not Found", client.head());
    }

    @ParameterizedTest
    @ValueSource(
            strings = { "/v2/app/referrers/sha256:0000000000000000000000000000000000000000000000000000000000000000",
                    "/v2/app/manifests/" + LETTERS + LETTERS + "a", "/v2/app/tags/list", "/v2/_catalog", "/v2/open/",
                    "/v2/App/blobs/sha256:0000000000000000000000000000000000000000000000000000000000000000",
                    "/v2/app/blobs/uploads/" })
    void knowsNothingElseAndAsksNoUpstream(final String path) throws IOException {
        final var client = this.connect(OCI);
        client.request("GET", path);
        assertDocument("404 Not Found", NAME_UNKNOWN, client.response());
        client.request("HEAD", path);
        assertHeadOfRefusal("404 Not Found", client.head());
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void asksForTokenWithItsDocument() throws IOException {
        final var blob = path(CONTENT);
        final var path = "/v2/private/" + blob;
        final var client = this.connect(OCI_PRIVATE);
        client.request("GET", path);
        final var response = client.response();
        final var expected = documentHeaders(UNAUTHORIZED);
        expected.put("www-authenticate", "Basic realm=\"nucleus\"");
        assertEquals("HTTP/1.1 401 Unauthorized", response.status());
        assertEquals(expected, response.headers());
        assertEquals(UNAUTHORIZED, response.body());
        client.request("HEAD", path);
        final var head = client.head();
        assertEquals("HTTP/1.1 401 Unauthorized", head.status());
        assertEquals(Map.of("cache-control", "no-store", "www-authenticate", "Basic realm=\"nucleus\""),
                head.headers());

        client.request("GET", path, AccessTest.basic(this.upstream.unlisted));
        assertDocument("403 Forbidden", DENIED, client.response());
        assertEquals(List.of(), this.upstream.paths());

        this.upstream.publish("/oci-private/v2/" + blob, CONTENT, TYPE);
        client.request("GET", path, AccessTest.basic(this.upstream.valid));
        assertBlob(CONTENT, AccessTest.restricted(client.response()));
    }

    /** Without a token repository on the host for everyone, whatever is sent; with one for a token that opens it. */
    @ParameterizedTest
    @CsvSource({ "oci.example.org, none", "oci.example.org, bearer", "oci.example.org, made-up",
            "oci.example.org, valid", "oci.example.org, expired", "oci.example.org, unlisted",
            "mixed.example.org, valid", "private.example.org, valid" })
    void answersTheVersionCheck(final String host, final String login) throws IOException {
        final var fields = this.login(login);
        final var client = this.connect(host);
        client.request("GET", "/v2/", fields);
        assertVersionCheck(client.response());
        client.request("HEAD", "/v2/", fields);
        final var head = client.head();
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals(Map.of("cache-control", "no-store", "docker-distribution-api-version", "registry/2.0"),
                head.headers());
        // Nothing of a body follows the HEAD.
        client.request("GET", "/v2/", fields);
        assertVersionCheck(client.response());
        assertEquals(List.of(), this.log.entries());
    }

    /**
     * Also on the mixed host, where the token {@code unlisted} opens a repository of another format, which has no say.
     */
    @ParameterizedTest
    @CsvSource({ "mixed.example.org, none, 401 Unauthorized,", "private.example.org, none, 401 Unauthorized,",
            "mixed.example.org, unlisted, 403 Forbidden, token unlisted is not listed in access",
            "private.example.org, unlisted, 403 Forbidden, token unlisted is not listed in access",
            "mixed.example.org, expired, 401 Unauthorized, token expired has expired",
            "private.example.org, expired, 401 Unauthorized, token expired has expired",
            "mixed.example.org, made-up, 401 Unauthorized, unknown password",
            "private.example.org, made-up, 401 Unauthorized, unknown password",
            "mixed.example.org, bearer, 401 Unauthorized, the Authorization header is not one Basic login",
            "private.example.org, bearer, 401 Unauthorized, the Authorization header is not one Basic login" })
    void asksForLoginAtTheVersionCheck(final String host, final String login, final String status, final String reason)
            throws IOException {
        final var fields =
                Stream.concat(Stream.of(AccessTest.FORWARDED), Stream.of(this.login(login))).toArray(String[]::new);
        final var document = status.startsWith("401") ? UNAUTHORIZED : DENIED;
        final var headOnly =
                new HashMap<>(Map.of("cache-control", "no-store", "docker-distribution-api-version", "registry/2.0"));
        if (status.startsWith("401")) {
            headOnly.put("www-authenticate", "Basic realm=\"nucleus\"");
        }
        final var headers = documentHeaders(document);
        headers.putAll(headOnly);
        final var client = this.connect(host);
        client.request("GET", "/v2/", fields);
        final var response = client.response();
        assertEquals("HTTP/1.1 " + status, response.status());
        assertEquals(headers, response.headers());
        assertEquals(document, response.body());
        client.request("HEAD", "/v2/", fields);
        final var head = client.head();
        assertEquals("HTTP/1.1 " + status, head.status());
        assertEquals(headOnly, head.headers());
        // Nothing of a body follows the HEAD, and the connection is still good.
        client.request("GET", "/v2/", AccessTest.basic(this.upstream.valid));
        assertVersionCheck(client.response());
        assertEquals(
                reason == null ? List.of()
                        : Collections.nCopies(2, "WARN Refused a request for /v2/ from 203.0.113.7: " + reason),
                this.log.entries());
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void readsOpenImageBesideRestrictedOneAsBefore() throws IOException {
        final var open = path(CONTENT);
        final var restricted = path(CONTENT);
        this.upstream.publish("/oci-mixed/v2/" + open, CONTENT, TYPE);
        this.upstream.publish("/oci-mixed-private/v2/" + restricted, CONTENT, TYPE);
        final var client = this.connect(OCI_MIXED);
        client.request("GET", "/v2/" + open);
        assertBlob(CONTENT, client.response());
        client.request("GET", "/v2/private/" + restricted);
        assertEquals("HTTP/1.1 401 Unauthorized", client.response().status());
        client.request("GET", "/v2/private/" + restricted, AccessTest.basic(this.upstream.valid));
        assertBlob(CONTENT, AccessTest.restricted(client.response()));
        assertEquals(List.of("/oci-mixed/v2/" + open, "/oci-mixed-private/v2/" + restricted), this.upstream.paths());
    }

    /** The header field with which a request of this kind logs in, if it does. */
    private String[] login(final String kind) {
        return switch (kind) {
            case "made-up" -> new String[] { AccessTest.basic(RepositoryUpstream.token()) };
            case "valid" -> new String[] { AccessTest.basic(this.upstream.valid) };
            case "expired" -> new String[] { AccessTest.basic(this.upstream.expired) };
            case "unlisted" -> new String[] { AccessTest.basic(this.upstream.unlisted) };
            case "bearer" -> new String[] { "Authorization: Bearer made-up" };
            default -> new String[0];
        };
    }

    /** The one repository of this host is below a path. */
    @Test
    void knowsNoImageWhereNoRepositoryFits() throws IOException {
        final var client = this.connect(OCI_PRIVATE);
        client.request("GET", "/v2/library/alpine/manifests/3");
        final var response = client.response();
        assertEquals("HTTP/1.1 404 Not Found", response.status());
        assertEquals(REFUSED, response.headers());
        assertEquals("", response.body());
    }

    @ParameterizedTest
    @CsvSource({ "npm.example.org, /v2/", "oci.example.org, /v2" })
    void answersNoVersionCheckElsewhere(final String host, final String path) throws IOException {
        final var client = this.connect(host);
        client.request("GET", path);
        final var response = client.response();
        assertEquals("HTTP/1.1 404 Not Found", response.status());
        assertEquals(REFUSED, response.headers());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/v2/", "/v2/app/blobs/sha256:00" })
    void refusesWrites(final String path) throws IOException {
        final var client = this.connect(OCI);
        client.request("POST", path);
        assertEquals("HTTP/1.1 405 Method Not Allowed", client.head().status());
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void failsIfTheUpstreamWantsToken() throws IOException {
        final var path = path(CONTENT);
        this.upstream.refuse("/oci-root/v2/" + path, 401);
        final var client = this.connect(OCI);
        client.request("GET", "/v2/" + path);
        final var response = client.response();
        assertEquals("HTTP/1.1 502 Bad Gateway", response.status());
        assertEquals(REFUSED, response.headers());
        assertEquals("", response.body());
        assertTrue(this.awaitLine("WARN No content").contains("status 401"));
    }

    /** A new image on each call, as for {@link #path}. */
    static String image() {
        return "library/i" + UUID.randomUUID().toString().replace("-", "");
    }

    static String digest(final byte[] content) {
        return Digest.sha256Of(content).toString();
    }

    /**
     * That of a blob of these bytes, below a new image on each call: nucleus remembers for a while what an upstream
     * does not have, longer than a test takes.
     */
    private static String path(final byte[] content) {
        return image() + "/blobs/" + digest(content);
    }

    static Map<String, String> headers(final byte[] content) {
        return new HashMap<>(Capture.ofContent(
                Map.of("content-type", TYPE, "content-length", Integer.toString(content.length), "accept-ranges",
                        "bytes", "etag", Capture.tag(content), "docker-content-digest", digest(content))));
    }

    /** The head of a blob that nucleus has not verified yet, which names its digest all the same. */
    private static void assertUnverifiedHead(final byte[] content, final Capture head) {
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals(digest(content), head.headers().get("docker-content-digest"));
        assertEquals(Integer.toString(content.length), head.headers().get("content-length"));
        assertEquals("no-store", head.headers().get("cache-control"));
    }

    private static void assertVersionCheck(final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(Map.of("cache-control", "no-store", "content-type", "application/json", "content-length", "2",
                "docker-distribution-api-version", "registry/2.0"), response.headers());
        assertEquals("{}", response.body());
    }

    private static void assertBlob(final byte[] content, final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(headers(content), response.headers());
        assertEquals(new String(content, ISO_8859_1), response.body());
    }

    static String error(final String code, final String message) {
        return "{\"errors\":[{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}]}";
    }

    private static Map<String, String> documentHeaders(final String document) {
        return new HashMap<>(Map.of("cache-control", "no-store", "content-type", "application/json", "content-length",
                Integer.toString(document.length())));
    }

    /** Checks that a GET and a HEAD of each path are denied with a registry's error, and that no upstream was asked. */
    static void assertDeniedDocuments(final RepositoryTests test, final List<String> paths) throws IOException {
        for (final var path : paths) {
            final var client = test.connect(OCI);
            client.request("GET", path);
            assertDocument("403 Forbidden", DENIED, client.response());
            client.request("HEAD", path);
            assertHeadOfRefusal("403 Forbidden", client.head());
        }
        assertEquals(List.of(), test.upstream.paths());
    }

    static void assertDocument(final String status, final String document, final Capture response) {
        assertEquals("HTTP/1.1 " + status, response.status());
        assertEquals(documentHeaders(document), response.headers());
        assertEquals(document, response.body());
    }

    /** As for every refusal, a HEAD gets neither type nor length. */
    static void assertHeadOfRefusal(final String status, final Capture response) {
        assertEquals("HTTP/1.1 " + status, response.status());
        assertEquals(Map.of("cache-control", "no-store"), response.headers());
    }
}
