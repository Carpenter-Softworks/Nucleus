package de.vptr.nucleus.app.nvd;

import static de.vptr.nucleus.app.RepositoryUpstream.gzip;
import static de.vptr.nucleus.app.RepositoryUpstream.meta;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.RepositoryRequests;
import de.vptr.nucleus.app.RepositoryUpstream;
import de.vptr.nucleus.app.fill.Capture;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/** NVD's data feeds from the request to the upstream and back. */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NvdEndpointTest extends RepositoryRequests {

    private static final byte[] JSON = "{\"vulnerabilities\":[]}".getBytes(US_ASCII);
    private static final byte[] PACKED = gzip(JSON);
    private static final byte[] META = meta(PACKED.length, JSON);
    private static final String META_PATH = "/nvd/nvdcve-2.0-2024.meta";
    private static final String FEED_PATH = "/nvd/nvdcve-2.0-2024.json.gz";

    @Test
    void passesMetaOnAsItIs() throws IOException {
        this.upstream.publishFeed("2024", META, PACKED);
        final var client = this.connect();
        client.request("GET", META_PATH);
        assertContent(META, "text/plain", client.response());
        assertEquals(List.of(META_PATH), this.upstream.paths());
        this.upstream.forgetRequests();

        client.request("GET", META_PATH);
        assertContent(META, "text/plain", client.response());
        assertEquals(List.of(), this.upstream.paths());
    }

    /** The .meta is read through the cache first, and asked for once more for the pair. */
    @Test
    void fetchesFeedOnceAndServesItFromTheStore() throws IOException {
        this.upstream.publishFeed("2024", META, PACKED);
        final var client = this.connect();
        client.request("GET", FEED_PATH);
        assertContent(PACKED, "application/x-gzip", client.response());
        assertEquals(List.of(META_PATH, META_PATH, FEED_PATH), this.upstream.paths());
        this.upstream.forgetRequests();

        client.request("GET", FEED_PATH);
        assertContent(PACKED, "application/x-gzip", client.response());
        client.request("HEAD", FEED_PATH);
        final var head = client.head();
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals(headers(PACKED, "application/x-gzip"), head.headers());
        assertEquals(List.of(), this.upstream.paths());
    }

    /** The last one is what a feed is cached under. */
    @ParameterizedTest
    @ValueSource(strings = { "/nvd/cache.properties", "/nvd/nvdcve-2.0-recent.meta", "/nvd/nvdcve-modified.meta",
            "/nvd/nvdcve-2.0-2024.json", "/nvd/nvdcve-2.0-2024.json.gz/2026-12-25T23:00:09Z" })
    void servesNothingElseAndAsksNoUpstream(final String path) throws IOException {
        this.assertRefused("HTTP/1.1 404 Not Found", path);
        assertEquals(List.of(), this.upstream.paths());
    }

    /** The denied feed in each spelling that is accepted. Its .meta may still be asked for. */
    @ParameterizedTest
    @ValueSource(strings = { "/nvd/nvdcve-2.0-2003.json.gz", "/nvd/nvdcve-2.0-2003.json.gz?a=b",
            "/nvd/%6Evdcve-2.0-2003.json.gz", "/nvd/nvdcve-2%2E0-2003%2Ejson%2egz", "/n%76d/nvdcve-2.0-2003.json.gz" })
    void refusesDeniedFeedAndAsksNoUpstreamForIt(final String path) throws IOException {
        this.upstream.publishFeed("2003", META, PACKED);
        this.assertRefused("HTTP/1.1 403 Forbidden", path);
        final var client = this.connect();
        client.request("HEAD", path);
        assertEquals("HTTP/1.1 403 Forbidden", client.head().status());
        assertEquals(List.of("/nvd/nvdcve-2.0-2003.meta"), this.upstream.paths());
    }

    /** Another hash, then a GZIP with a wrong checksum in its trailer. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void refusesFeedThatItsMetaDoesNotVouchFor(final boolean otherHash) throws IOException {
        final var packed = PACKED.clone();
        if (!otherHash) {
            // The CRC-32 is in the four bytes before the length, which ends the member.
            packed[packed.length - 8]++;
        }
        this.upstream.publishFeed("2024", meta(packed.length, otherHash ? META : JSON), packed);
        this.assertRefused("HTTP/1.1 502 Bad Gateway", FEED_PATH);
        assertEquals(List.of(META_PATH, META_PATH, FEED_PATH), this.upstream.paths());
        // The line can follow the response; the timeout of the class ends a wait for one that never comes.
        while (this.log.entries().stream().noneMatch(entry -> entry.startsWith("WARN Security event"))) {
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(1));
        }
        this.upstream.forgetRequests();

        this.assertRefused("HTTP/1.1 502 Bad Gateway", FEED_PATH);
        assertEquals(List.of(META_PATH, FEED_PATH), this.upstream.paths());
    }

    @Test
    void refusesFeedOfAnotherLengthAfterAskingTwice() throws IOException {
        this.upstream.publishFeed("2024", meta(PACKED.length + 1, JSON), PACKED);
        this.assertRefused("HTTP/1.1 502 Bad Gateway", FEED_PATH);
        assertEquals(List.of(META_PATH, META_PATH, FEED_PATH, META_PATH, FEED_PATH), this.upstream.paths());
    }

    private static Map<String, String> headers(final byte[] content, final String type) {
        return Capture.ofContent(Map.of("content-type", type, "content-length", Integer.toString(content.length),
                "accept-ranges", "bytes", "etag", Capture.tag(content)));
    }

    private static void assertContent(final byte[] content, final String type, final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(headers(content, type), response.headers());
        assertArrayEquals(content, response.body().getBytes(ISO_8859_1));
    }
}
