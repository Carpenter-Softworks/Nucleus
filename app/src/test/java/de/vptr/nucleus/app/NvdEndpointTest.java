package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.RepositoryUpstream.gzip;
import static de.vptr.nucleus.app.RepositoryUpstream.meta;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.fill.Capture;
import de.vptr.nucleus.app.fill.LogCapture;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/** NVD's data feeds from the request to the upstream and back. */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NvdEndpointTest extends RepositoryTests {

    private static final byte[] JSON = "{\"vulnerabilities\":[]}".getBytes(US_ASCII);
    private static final byte[] PACKED = gzip(JSON);
    private static final byte[] META = meta(PACKED.length, JSON);
    private static final String META_PATH = "/nvd/nvdcve-2.0-2024.meta";
    private static final String FEED_PATH = "/nvd/nvdcve-2.0-2024.json.gz";
    /** A date after that of {@link #META}. */
    private static final String LATER = "2026-12-26T18:00:09-05:00";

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
        this.awaitLine("WARN Security event");
        this.upstream.forgetRequests();
        this.log.close();
        this.log = new LogCapture();

        this.assertRefused("HTTP/1.1 502 Bad Gateway", FEED_PATH);
        assertEquals(List.of(META_PATH, FEED_PATH), this.upstream.paths());
        // Awaited, so that no later test's capture takes it.
        this.awaitLine("WARN Security event");
    }

    /** The flag for a file name, which gzip sets for a file that it packs. */
    @Test
    void refusesFeedWhoseHeaderHasOptionalField() throws IOException {
        final var packed = PACKED.clone();
        packed[3] = 8;
        this.upstream.publishFeed("2013", meta(packed.length, JSON), packed);
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/nvd/nvdcve-2.0-2013.json.gz");
        final var line = this.awaitLine("WARN Security event, no content: IOException: localhost:");
        assertTrue(line.contains(": a GZIP that was refused, caused by RefusedDocumentException: "
                + "A GZIP header with optional fields, which are not read; for "), line);
    }

    @Test
    void refusesFeedOfAnotherLengthAfterAskingTwice() throws IOException {
        this.upstream.publishFeed("2024", meta(PACKED.length + 1, JSON), PACKED);
        this.assertRefused("HTTP/1.1 502 Bad Gateway", FEED_PATH);
        assertEquals(List.of(META_PATH, META_PATH, FEED_PATH, META_PATH, FEED_PATH), this.upstream.paths());
    }

    @Test
    void followsTheDateOfTheStoredMeta() throws IOException, SQLException {
        final var client = this.connect();
        this.upstream.publishFeed("2010", META, PACKED);
        client.request("GET", "/nvd/nvdcve-2.0-2010.json.gz");
        assertContent(PACKED, "application/x-gzip", client.response());

        final var json = "{\"vulnerabilities\":[1]}".getBytes(US_ASCII);
        final var packed = gzip(json);
        this.upstream.publishFeed("2010", meta(packed.length, json, LATER), packed);
        this.expire("nvdcve-2.0-2010.meta");
        this.upstream.forgetRequests();

        client.request("GET", "/nvd/nvdcve-2.0-2010.json.gz");
        assertContent(packed, "application/x-gzip", client.response());
        assertEquals(List.of("/nvd/nvdcve-2.0-2010.meta", "/nvd/nvdcve-2.0-2010.meta", "/nvd/nvdcve-2.0-2010.json.gz"),
                this.upstream.paths());
    }

    @Test
    void refusesRatherThanServesTheFeedOfAnEarlierDate() throws IOException, SQLException {
        final var client = this.connect();
        this.upstream.publishFeed("2011", META, PACKED);
        client.request("GET", "/nvd/nvdcve-2.0-2011.json.gz");
        assertContent(PACKED, "application/x-gzip", client.response());

        this.upstream.publishFeed("2011", meta(PACKED.length + 1, JSON, LATER), PACKED);
        this.expire("nvdcve-2.0-2011.meta");
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/nvd/nvdcve-2.0-2011.json.gz");
    }

    /**
     * The upstream holds back the last byte until the client has the head, so that the response has begun before the
     * feed can be refused.
     */
    @Test
    void breaksOffLargeFeedThatItsMetaDoesNotVouchFor() throws IOException {
        final var json = new byte[200 * 1024];
        new Random(1).nextBytes(json);
        final var packed = gzip(json);
        final var path = "/nvd/nvdcve-2.0-2012.json.gz";
        final var release = new CountDownLatch(1);
        this.upstream.publishFeed("2012", meta(packed.length, JSON), packed);
        this.upstream.answer(path, exchange -> {
            exchange.sendResponseHeaders(200, packed.length);
            final var body = exchange.getResponseBody();
            body.write(packed, 0, packed.length - 1);
            body.flush();
            try {
                release.await();
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
            body.write(packed, packed.length - 1, 1);
            exchange.close();
        });
        final var client = this.connect();
        try {
            client.request("GET", path);
            final var head = client.head();
            assertEquals("HTTP/1.1 200 OK", head.status());
            assertEquals(Integer.toString(packed.length), head.headers().get("content-length"));
        } finally {
            release.countDown();
        }
        final var received = client.untilClosed().body().length();
        assertTrue(received <= packed.length - 64 * 1024, () -> received + " bytes of " + packed.length);
        this.awaitLine("WARN Security event");

        this.upstream.refuse(path, 503);
        this.upstream.forgetRequests();
        this.assertRefused("HTTP/1.1 502 Bad Gateway", path);
        assertEquals(List.of("/nvd/nvdcve-2.0-2012.meta", path), this.upstream.paths());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/nvd/nvdcve-2.0-2005.meta", "/nvd/nvdcve-2.0-2005.json.gz" })
    void refusesFeedWhoseMetaIsDenied(final String path) throws IOException {
        this.upstream.publishFeed("2005", META, PACKED);
        this.assertRefused("HTTP/1.1 403 Forbidden", path);
        assertEquals(List.of(), this.upstream.paths());
    }

    /** Forgets the stored .meta of this name, so that it is asked for again. */
    private void expire(final String meta) throws SQLException {
        try (var connection = this.dataSource.getConnection();
                var statement = connection.prepareStatement("DELETE FROM cache_entry WHERE path = ?")) {
            statement.setString(1, meta);
            assertEquals(1, statement.executeUpdate());
        }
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
