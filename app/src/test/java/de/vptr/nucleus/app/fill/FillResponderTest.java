package de.vptr.nucleus.app.fill;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.InstantSource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response.Status;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.store.IndexTables;
import de.vptr.nucleus.app.store.JdbcCacheIndex;
import de.vptr.nucleus.core.access.AccessRules;
import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.config.AccessToken;
import de.vptr.nucleus.core.config.Downloads;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.fill.FillListener;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StoreLimits;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;

/**
 * What clients get on the wire, and what stays behind on the server. Unless a test says otherwise there is room for one
 * reader, so one that is left open fails the next request.
 */
@QuarkusTest
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
// One method for each thing a client can see, and they all share the server and the helpers that drive it. The class's
// complexity is the sum of those many simple methods.
@SuppressWarnings({ "PMD.TooManyMethods", "PMD.CyclomaticComplexity" })
class FillResponderTest {

    private static final int REPETITIONS = 20;
    private static final byte[] LARGE = randomBytes(1 << 20);
    private static final byte[] SMALL = randomBytes(1024);
    private static final byte[] STORMED = randomBytes(256 << 10);
    private static final int CLIENTS = 100;
    private static final DenyRules NO_RULES = new DenyRules(Set.of(), Map.of());
    private static final String REFUSAL = "Cache-Control: no-store\r\ncontent-length: 0\r\n\r\n";
    private static final String NOT_FOUND = "HTTP/1.1 404 Not Found\r\n" + REFUSAL;
    private static final String BAD_GATEWAY = "HTTP/1.1 502 Bad Gateway\r\n" + REFUSAL;
    private static final String FORBIDDEN = "HTTP/1.1 403 Forbidden\r\n" + REFUSAL;
    private static final String UNAVAILABLE = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 30\r\n" + REFUSAL;
    private static final Map<String, String> UNGUARDED =
            Map.of("x-content-type-options", "filter", "Content-SECURITY-policy", "script-src *", "content-disposition",
                    "inline", "Cross-origin-resource-POLICY", "cross-origin");

    @Inject
    CacheIndex index;

    @Inject
    FillEndpoint endpoint;

    @Inject
    AgroalDataSource dataSource;

    @TestHTTPResource("/fills/")
    URL url;

    @TempDir
    Path root;

    private final BlockingQueue<Handling> handlings = new LinkedBlockingQueue<>();
    private final Queue<Thread> fillThreads = new ConcurrentLinkedQueue<>();
    private CacheFills fills;
    private LogCapture log;

    /** What a reading can do with the failure of a read. */
    enum Handled {
        SWALLOWED, REPLACED, WRAPPED;

        void handle(final IOException failure) throws IOException {
            if (this == REPLACED) {
                throw new IOException("no document", failure);
            }
            if (this == WRAPPED) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    /** A request on the server. Its thread ends when Quarkus is done with it too. */
    private record Handling(HttpServerRequest request, Thread thread, Context eventLoop) {
    }

    /** A range as requested, and where the bytes it names begin and end. */
    private record Part(String range, int from, int to) {
    }

    /** What an upstream can do wrong after it declared the content. */
    enum Fault {
        CORRUPT, TRUNCATED, OVERLONG;

        PausedUpstream upstream(final byte[] content) {
            final var sent = Arrays.copyOf(content, content.length + switch (this) {
                case CORRUPT -> 0;
                case TRUNCATED -> -1;
                case OVERLONG -> 1;
            });
            if (this == CORRUPT) {
                sent[sent.length - 1]++;
            }
            return new PausedUpstream(sent, content);
        }
    }

    /** Opening a store refuses or drops entries whose files another test had, so the shared tables are emptied. */
    @BeforeEach
    void open() throws IOException, SQLException {
        IndexTables.empty(this.dataSource);
        this.fills = this.fills(this.index, 9, 1);
        this.log = new LogCapture();
    }

    @AfterEach
    void close() throws SQLException {
        this.endpoint.clear();
        this.log.close();
        IndexTables.empty(this.dataSource);
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void refusedContentIsCutOff(final Fault fault) throws Exception {
        for (var i = 0; i < REPETITIONS; i++) {
            final var upstream = fault.upstream(LARGE);
            try (var client = this.connect()) {
                client.get(this.serve(this.fills, upstream,
                        Map.of("etag", "\"own\"", "ACCEPT-RANGES", "bytes", "Last-Modified", "today")));
                client.head();
                upstream.resume();
                client.untilClosed().assertCutOffWithin(LARGE);
            }
            this.awaitHandled();
        }
        this.assertLogged(REPETITIONS);
    }

    /** As pip does by itself. The good content is stored by the time of the second request, or arrives with it. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void refusedContentIsNotContinued(final boolean stored) throws Exception {
        final var resource = resource();
        final var corrupt = Fault.CORRUPT.upstream(LARGE);
        final String tag;
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, resource, corrupt, new FillLog(), Map.of()));
            tag = client.head().headers().get("etag");
            corrupt.resume();
            client.untilClosed().assertCutOffWithin(LARGE);
        }
        this.assertLogged(1);
        final var path = this.serve(this.fills, resource, new PausedUpstream(LARGE).resume(), new FillLog(), Map.of());
        try (var client = this.connect()) {
            if (stored) {
                this.store(client, path, LARGE);
            }
            client.request("GET", path, "Range: bytes=100000-", "If-Range: " + tag);
            client.response().assertComplete(LARGE);
        }
        this.assertLogged(1);
    }

    /** Its response would be taken for the bytes that are missing. */
    @ParameterizedTest
    @EnumSource(Fault.class)
    void requestBehindOneCutOffIsNotAnswered(final Fault fault) throws Exception {
        final var next = this.url.getPath() + "next";
        this.endpoint.handle("next", context -> context.response().end("next"));
        for (var i = 0; i < REPETITIONS; i++) {
            final var upstream = fault.upstream(LARGE);
            try (var client = this.connect()) {
                client.get(this.serve(this.fills, upstream), next);
                client.head();
                upstream.resume();
                client.untilClosed().assertCutOffWithin(LARGE);
            }
            this.awaitHandled();
        }
        this.assertLogged(REPETITIONS);
    }

    @Test
    void contentRefusedBeforeTheResponseBeganGivesBadGateway() throws Exception {
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, Fault.CORRUPT.upstream(SMALL).resume()));
            assertEquals(BAD_GATEWAY, client.response().raw());
            client.get(this.serve(this.fills, new PausedUpstream(SMALL).resume()));
            client.response().assertVerified(SMALL);
        }
        this.assertLogged(1);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 1 << 20 })
    void goodContentIsCompleteAndLeavesTheConnectionUsable(final int length) throws Exception {
        final var content = randomBytes(length);
        final var upstream = new PausedUpstream(content).resume();
        final var path = this.serve(this.fills, upstream);
        try (var client = this.connect()) {
            for (var i = 0; i < 2; i++) {
                client.get(path);
                final var response = client.response();
                // Only the first response can begin while the content arrives, and only for large content.
                if (i == 0 && length > 64 << 10) {
                    response.assertComplete(content);
                } else {
                    response.assertVerified(content);
                }
                this.awaitHandled();
            }
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    @Test
    void contentWithoutDeclaredLengthIsVerifiedBeforeItIsSent() throws Exception {
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, Fault.CORRUPT.upstream(LARGE).withoutLength().resume()));
            assertEquals(BAD_GATEWAY, client.response().raw());
            client.get(this.serve(this.fills, new PausedUpstream(LARGE).withoutLength().resume()));
            client.response().assertVerified(LARGE);
        }
        this.assertLogged(1);
    }

    @Test
    void contentThatDoesNotExistIsNotFound() throws Exception {
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, () -> {
                throw FillException.notFound("gone");
            }));
            assertEquals(NOT_FOUND, client.response().raw());
            client.get(this.serve(this.fills, new PausedUpstream(SMALL).resume()));
            client.response().assertVerified(SMALL);
        }
        this.assertLogged(0);
    }

    /** The content can change and is stale at once, so the second request refreshes it, which fails. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void staleCopyIsAnsweredLikeAnyVerifiedContent(final boolean needsToken) throws Exception {
        final var stale = new Resource(new ResourceKey(UUID.randomUUID().toString(), "upstream", "index"),
                Optional.of(new Freshness(Duration.ZERO, Duration.ofDays(1), false)), Verification.VERIFIED);
        final var stored = this.serve(this.fills, stale, new PausedUpstream(SMALL).resume(), new FillLog(), Map.of());
        final var grant = needsToken ? tokenGrant(stale) : grant(stale);
        final var responder = new FillResponder(this.fills, new FillLog());
        final var path = this.handle(context -> responder.send(context, grant, stale, () -> {
            throw new UpstreamUnavailableException("upstream.example: 503");
        }, Map.of()));
        final var caching = needsToken ? Map.of("cache-control", "private") : Map.<String, String>of();
        try (var client = this.connect()) {
            this.store(client, stored, SMALL);
            client.get(path);
            client.response().assertVerified(SMALL, caching);
            this.awaitHandled();
            client.request("GET", path, "If-None-Match: " + Capture.tag(SMALL));
            assertEquals("HTTP/1.1 304 Not Modified", client.head().status());
            this.awaitHandled();
            client.request("HEAD", path);
            final var headers = Capture.ofContent(Map.of("content-length", Integer.toString(SMALL.length), "etag",
                    Capture.tag(SMALL), "accept-ranges", "bytes"));
            headers.putAll(caching);
            assertEquals(headers, client.head().headers());
            this.awaitHandled();
        }
        for (final var fill : this.fillThreads) {
            fill.join();
        }
        // Only the first refresh asked: the upstream could not be reached, so the next ones did not try.
        assertEquals(1, this.log.entries().size(), () -> this.log.entries().toString());
        assertTrue(this.log.entries().getFirst().startsWith("WARN Refresh failed, serving the copy of "),
                () -> this.log.entries().toString());
    }

    @Test
    void partOfStoredContentIsSent() throws Exception {
        final var upstream = new PausedUpstream(LARGE).resume();
        final var path = this.serve(this.fills, upstream);
        try (var client = this.connect()) {
            this.store(client, path, LARGE);
            final var length = LARGE.length;
            for (final var part : List.of(new Part("0-99999", 0, 100_000), new Part("200000-399999", 200_000, 400_000),
                    new Part("-100000", length - 100_000, length))) {
                client.request("GET", path, "Range: bytes=" + part.range());
                client.response().assertPart(LARGE, part.from(), part.to());
                this.awaitHandled();
            }
            // Sent twice, it counts as several ranges.
            client.request("GET", path, "Range: bytes=0-9", "Range: bytes=20-29");
            client.response().assertVerified(LARGE);
            this.awaitHandled();
            client.request("GET", path, "Range: bytes=10-19", "If-Range: " + Capture.tag(LARGE));
            client.response().assertPart(LARGE, 10, 20);
            this.awaitHandled();
            client.request("GET", path, "Range: bytes=10-19", "If-Range: " + Capture.tag(SMALL));
            client.response().assertVerified(LARGE);
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    @Test
    void unsatisfiableRangeCarriesNoContentHeaders() throws Exception {
        final var path = this.serve(this.fills, new PausedUpstream(SMALL).type("a/upstream").resume(),
                Map.of("Cache-Control", "public", "Content-Type", "a/adapter"));
        try (var client = this.connect()) {
            client.get(path);
            client.response();
            this.awaitHandled();
            client.request("GET", path, "Range: bytes=1024-");
            final var refused = client.head();
            assertEquals("HTTP/1.1 416 Requested Range Not Satisfiable", refused.status());
            assertEquals(Map.of("content-range", "bytes */1024", "content-length", "0"), refused.headers());
            this.awaitHandled();
            client.get(this.serve(this.fills, new PausedUpstream(SMALL).resume()));
            client.response().assertVerified(SMALL);
        }
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    @Test
    void unchangedContentIsNotSentAgain() throws Exception {
        final var path = this.serve(this.fills, new PausedUpstream(SMALL).type("a/upstream").resume(),
                Map.of("Cache-Control", "public"));
        final var adapted = this.serve(this.fills, new PausedUpstream(SMALL).type("a/upstream").resume(),
                Map.of("Content-Type", "a/adapter"));
        try (var client = this.connect()) {
            client.get(path);
            client.response();
            this.awaitHandled();
            client.request("GET", path, "If-None-Match: \"other\"", "If-None-Match: " + Capture.tag(SMALL));
            final var unchanged = client.head();
            assertEquals("HTTP/1.1 304 Not Modified", unchanged.status());
            assertEquals(Capture.ofContent(
                    Map.of("etag", Capture.tag(SMALL), "cache-control", "public", "content-type", "a/upstream")),
                    unchanged.headers());
            this.awaitHandled();
            client.request("GET", adapted, "If-None-Match: " + Capture.tag(SMALL));
            assertEquals(Capture.ofContent(Map.of("etag", Capture.tag(SMALL), "content-type", "a/adapter")),
                    client.head().headers());
            this.awaitHandled();
            client.get(this.serve(this.fills, new PausedUpstream(SMALL).resume()));
            client.response().assertVerified(SMALL);
        }
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** Content that still arrives is no-store for everyone, see {@link Capture#assertArriving}. */
    @Test
    void contentThatNeedsTokenIsForNoSharedCache() throws Exception {
        final var resource = resource();
        final var grant = tokenGrant(resource);
        final var upstream = new PausedUpstream(LARGE);
        final var responder = new FillResponder(this.fills, new FillLog());
        final var path = this.handle(
                context -> responder.send(context, grant, resource, upstream, Map.of("Cache-Control", "public")));
        try (var client = this.connect()) {
            client.get(path);
            client.head().assertArriving(LARGE, Map.of());
            upstream.resume();
            client.rest();
            this.awaitHandled();
            for (final var field : Map.of("Accept: */*", 200, "Range: bytes=0-9", 206, "Range: bytes=9999999-", 416,
                    "If-None-Match: " + Capture.tag(LARGE), 304).entrySet()) {
                client.request("GET", path, field.getKey());
                final var response = field.getValue() == 304 ? client.head() : client.response();
                assertTrue(response.status().startsWith("HTTP/1.1 " + field.getValue()), response.status());
                assertEquals("private", response.headers().get("cache-control"), response.status());
                this.awaitHandled();
            }
            client.request("HEAD", path);
            assertEquals("private", client.head().headers().get("cache-control"));
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
    }

    /** The request that starts the fill, and one that joins it. */
    @Test
    void rangeOnArrivingContentGetsAllOfIt() throws Exception {
        final var cache = this.fills(this.index, 9, 2);
        final var upstream = new PausedUpstream(LARGE);
        final var path = this.serve(cache, upstream);
        try (var starter = this.connect(); var joiner = this.connect()) {
            for (final var client : List.of(starter, joiner)) {
                client.request("GET", path, "Range: bytes=0-99", "If-None-Match: " + Capture.tag(LARGE));
                final var head = client.head();
                assertEquals("HTTP/1.1 200 OK", head.status());
                head.assertArriving(LARGE, Map.of());
            }
            upstream.resume();
            starter.rest().assertComplete(LARGE);
            joiner.rest().assertComplete(LARGE);
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
    }

    @Test
    void countsTheRunningFills() throws Exception {
        final var upstream = new PausedUpstream(LARGE);
        final var responder = new FillResponder(this.fills, new FillLog());
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, upstream));
            client.head();
            assertEquals(1, responder.runningFills());
            upstream.resume();
            client.rest();
            this.awaitHandled();
        }
        // The fill gives up its place only after its content is published.
        while (responder.runningFills() > 0) {
            LockSupport.parkNanos(1000);
        }
    }

    @Test
    void headHasTheHeadersOfGet() throws Exception {
        final var path = this.serve(this.fills, new PausedUpstream(LARGE).type("a/upstream").resume(),
                Map.of("Cache-Control", "public"));
        try (var client = this.connect()) {
            client.get(path);
            client.response();
            this.awaitHandled();
            client.get(path);
            final var got = client.response();
            assertEquals(Capture.tag(LARGE), got.headers().get("etag"));
            this.awaitHandled();
            // A HEAD ignores ranges.
            client.request("HEAD", path, "Range: bytes=0-9");
            final var head = client.head();
            assertEquals(got.status(), head.status());
            assertEquals(got.headers(), head.headers());
            this.awaitHandled();
            client.request("HEAD", path, "If-None-Match: " + Capture.tag(LARGE));
            assertEquals("HTTP/1.1 304 Not Modified", client.head().status());
            this.awaitHandled();
            // Were there a body, it would come before this response.
            client.get(this.serve(this.fills, new PausedUpstream(SMALL).resume()));
            client.response().assertVerified(SMALL);
        }
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** A fill that went on would wait for the upstream for good, and so would this test for it. */
    @Test
    void headOfLargeMissingContentFetchesOnlyItsHead() throws Exception {
        final var upstream = new PausedUpstream(LARGE);
        final var path = this.serve(this.fills, upstream, Map.of("Cache-Control", "public"));
        try (var client = this.connect()) {
            client.request("HEAD", path);
            final var head = client.head();
            assertEquals("HTTP/1.1 200 OK", head.status());
            assertEquals(
                    Capture.ofContent(
                            Map.of("content-length", Integer.toString(LARGE.length), "cache-control", "no-store")),
                    head.headers());
            this.assertLogged(0);
            assertEquals(1, upstream.fetches());
            OpenFiles.assertNoneIn(this.root);
            upstream.resume();
            client.get(path);
            final var got = client.response();
            assertEquals("no-store", got.headers().get("cache-control"));
            assertArrayEquals(LARGE, got.body().getBytes(StandardCharsets.ISO_8859_1));
        }
        assertEquals(2, upstream.fetches());
        this.assertLogged(0);
    }

    @Test
    void arrivingContentIsNotToBeStored() throws Exception {
        final var cache = this.fills(this.index, 9, 2);
        final var upstream = new PausedUpstream(LARGE);
        final var path = this.serve(cache, upstream, Map.of("Cache-Control", "public"));
        final var length = Integer.toString(LARGE.length);
        try (var starter = this.connect(); var client = this.connect()) {
            starter.get(path);
            starter.head().assertArriving(LARGE, Map.of());
            client.request("HEAD", path);
            assertEquals(Capture.ofContent(Map.of("content-length", length, "cache-control", "no-store")),
                    client.head().headers());
            client.get(path);
            client.head().assertArriving(LARGE, Map.of());
            upstream.resume();
            for (final var each : List.of(starter, client)) {
                assertArrayEquals(LARGE, each.rest().body().getBytes(StandardCharsets.ISO_8859_1));
            }
            // All three, so that the content is published and the readers are closed.
            this.assertLogged(0);
            client.request("HEAD", path);
            assertEquals(Capture.ofContent(Map.of("content-length", length, "cache-control", "public", "etag",
                    Capture.tag(LARGE), "accept-ranges", "bytes")), client.head().headers());
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
    }

    /** Such content is verified before it is described. */
    @ParameterizedTest
    @CsvSource({ "1024, true", "65536, true", "1048576, false" })
    void headOfSmallOrUndeclaredMissingContentHasTheTag(final int length, final boolean declared) throws Exception {
        final var content = randomBytes(length);
        final var whole = new PausedUpstream(content).resume();
        final var upstream = declared ? whole : whole.withoutLength();
        try (var client = this.connect()) {
            client.request("HEAD", this.serve(this.fills, upstream));
            assertEquals(Capture.ofContent(Map.of("content-length", Integer.toString(length), "etag",
                    Capture.tag(content), "accept-ranges", "bytes")), client.head().headers());
        }
        this.assertLogged(0);
        assertEquals(1, upstream.fetches());
    }

    @Test
    void headOfFailedContentHasTheStatusOfGet() throws Exception {
        final var limited = this.fills(this.index, 1, 9);
        final var upstream = new PausedUpstream(LARGE);
        try (var first = this.connect(); var client = this.connect()) {
            client.request("HEAD", this.serve(this.fills, () -> {
                throw FillException.notFound("gone");
            }));
            assertEquals(headOf(NOT_FOUND), client.head().raw());
            client.request("HEAD", this.serve(this.fills, Fault.CORRUPT.upstream(SMALL).resume()));
            assertEquals(headOf(BAD_GATEWAY), client.head().raw());
            first.get(this.serve(limited, upstream));
            first.head();
            client.request("HEAD", this.serve(limited, new PausedUpstream(SMALL).resume()));
            assertEquals(headOf(UNAVAILABLE), client.head().raw());
            upstream.resume();
            first.rest().assertComplete(LARGE);
        }
        this.assertLogged(2);
    }

    @Test
    void callerCannotSetWhatAnswerDecides() throws Exception {
        try (var client = this.connect()) {
            client.get(this.servePrepared(this.fills, new PausedUpstream(SMALL).resume(), Map.of()));
            assertEquals(
                    Capture.ofContent(Map.of("content-length", Integer.toString(SMALL.length), "etag",
                            Capture.tag(SMALL), "accept-ranges", "bytes", "cache-control", "public")),
                    client.response().headers());
        }
        this.assertLogged(0);
    }

    @Test
    void contentTypeOfTheUpstreamIsSentUnlessTheAdapterSetsOne() throws Exception {
        final var upstream = new PausedUpstream(SMALL).type("a/upstream").resume();
        final var resource = resource();
        final var plain = this.serve(this.fills, resource, upstream, new FillLog(), Map.of());
        final var adapted =
                this.serve(this.fills, resource, upstream, new FillLog(), Map.of("content-type", "a/adapter"));
        try (var client = this.connect()) {
            client.get(plain);
            assertEquals("a/upstream", client.response().headers().get("content-type"));
            this.awaitHandled();
            client.request("GET", plain, "Range: bytes=0-9");
            assertEquals("a/upstream", client.response().headers().get("content-type"));
            this.awaitHandled();
            client.get(adapted);
            assertEquals("a/adapter", client.response().headers().get("content-type"));
        }
        this.assertLogged(0);
    }

    @Test
    void refusalsDoNotCarryTheHeadersOfTheContent() throws Exception {
        final var headers = Map.of("Content-Type", "text/plain", "Cache-Control", "public", "content-length", "1");
        final var full = this.fills(this.index, 9, 1, 1, Long.MAX_VALUE);
        final var upstream = new PausedUpstream(LARGE);
        try (var first = this.connect(); var second = this.connect()) {
            first.get(this.serve(full, upstream, headers));
            final var head = first.head().raw();
            assertTrue(head.contains("\r\nContent-Type: text/plain\r\n"), head);
            assertTrue(head.contains("\r\nCache-Control: no-store\r\n"), head);
            second.get(this.servePrepared(full, new PausedUpstream(SMALL).resume(), headers));
            assertEquals(UNAVAILABLE, second.response().raw());
            second.get(this.servePrepared(this.fills, Fault.CORRUPT.upstream(SMALL).resume(), headers));
            assertEquals(BAD_GATEWAY, second.response().raw());
            second.get(this.servePrepared(this.fills, () -> {
                throw FillException.notFound("gone");
            }, headers));
            assertEquals(NOT_FOUND, second.response().raw());
            upstream.resume();
            final var whole = first.rest();
            assertEquals(LARGE.length, whole.contentLength());
            assertArrayEquals(LARGE, whole.body().getBytes(StandardCharsets.ISO_8859_1));
        }
        this.assertLogged(1);
    }

    @Test
    void dialectGetsTheDigestOfStoredContent() throws Exception {
        final var path = this.serve(this.fills, resource(), new PausedUpstream(SMALL).resume(), digestDialect());
        final var digest = Map.of("docker-content-digest", Digest.sha256Of(SMALL).toString());
        try (var client = this.connect()) {
            client.get(path);
            client.response().assertVerified(SMALL, digest);
            this.awaitHandled();
            client.request("GET", path, "Range: bytes=10-19");
            final var part = client.response();
            assertEquals("HTTP/1.1 206 Partial Content", part.status());
            assertEquals(digest.get("docker-content-digest"), part.headers().get("docker-content-digest"));
            this.awaitHandled();
            final var unchanged = Capture.ofContent(Map.of("etag", Capture.tag(SMALL)));
            unchanged.putAll(digest);
            client.request("GET", path, "If-None-Match: " + Capture.tag(SMALL));
            final var same = client.head();
            assertEquals("HTTP/1.1 304 Not Modified", same.status());
            assertEquals(unchanged, same.headers());
            this.awaitHandled();
            client.request("HEAD", path);
            unchanged.putAll(Map.of("accept-ranges", "bytes", "content-length", Integer.toString(SMALL.length)));
            assertEquals(unchanged, client.head().headers());
        }
        this.assertLogged(0);
    }

    @Test
    void dialectGetsNoDigestOfArrivingContent() throws Exception {
        final var upstream = new PausedUpstream(LARGE);
        final var digests = new LinkedBlockingQueue<Optional<Digest>>();
        final var recording = dialect(sha256 -> {
            digests.add(sha256);
            return sha256.map(digest -> Map.of("Docker-Content-Digest", digest.toString())).orElse(Map.of());
        }, status -> Optional.empty());
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, resource(), upstream, recording));
            client.head().assertArriving(LARGE, Map.of());
            upstream.resume();
            client.rest();
        }
        assertEquals(Optional.empty(), digests.take());
        this.assertLogged(0);
    }

    @Test
    void refusalHasTheTextOfTheDialect() throws Exception {
        // Not ASCII, so that bytes and characters differ in number.
        final var texts = dialect(sha256 -> Map.of(), status -> Optional
                .of("{\"status\":\"é " + status.getStatusCode() + "\"}").filter(text -> status != Status.BAD_GATEWAY));
        final var denied = resource();
        final var denying =
                this.denying(new DenyRules(Set.of(), Map.of(denied.key().repository(), Set.of(denied.key().path()))));
        final var forbidden = this.serve(denying, denied, new PausedUpstream(SMALL).resume(), texts);
        final var missing = this.serve(this.fills, resource(), () -> {
            throw FillException.notFound("gone");
        }, texts);
        final var corrupt = this.serve(this.fills, resource(), Fault.CORRUPT.upstream(SMALL).resume(), texts);
        try (var client = this.connect()) {
            for (final var refusal : List.of(Map.entry(forbidden, "403 Forbidden"),
                    Map.entry(missing, "404 Not Found"))) {
                final var body = "{\"status\":\"é " + refusal.getValue().substring(0, 3) + "\"}";
                final var bytes = body.getBytes(StandardCharsets.UTF_8);
                final var head = "HTTP/1.1 " + refusal.getValue()
                        + "\r\nCache-Control: no-store\r\nContent-Type: application/json\r\ncontent-length: ";
                client.get(refusal.getKey());
                assertEquals(head + bytes.length + Capture.BLANK_LINE + new String(bytes, StandardCharsets.ISO_8859_1),
                        client.response().raw());
                client.request("HEAD", refusal.getKey());
                assertEquals("HTTP/1.1 " + refusal.getValue() + "\r\nCache-Control: no-store" + Capture.BLANK_LINE,
                        client.head().raw());
            }
            // Were there a body after a HEAD, it would come before this response.
            client.get(corrupt);
            assertEquals(BAD_GATEWAY, client.response().raw());
            client.request("HEAD", corrupt);
            assertEquals(headOf(BAD_GATEWAY), client.head().raw());
        }
        // The denial and the corrupt content, which is fetched twice.
        this.assertLogged(3);
    }

    @Test
    void dialectCannotSetWhatIsNotTheCallersToSet() throws Exception {
        final var fields = new HashMap<>(UNGUARDED);
        fields.putAll(Map.of("etag", "\"own\"", "ACCEPT-RANGES", "none", "Content-length", "1", "content-RANGE", "x",
                "Last-Modified", "today", "transfer-encoding", "chunked"));
        final var path = this.serve(this.fills, resource(), new PausedUpstream(SMALL).resume(),
                dialect(sha256 -> fields, status -> Optional.empty()));
        try (var client = this.connect()) {
            client.get(path);
            client.response().assertVerified(SMALL);
        }
        this.assertLogged(0);
    }

    /** Neither an earlier filter nor the adapter wins, in whatever case it names them, and none appears twice. */
    @Test
    void callerCannotChangeWhatGuardsAgainstActiveContent() throws Exception {
        final var path = this.serveUnguarded(new PausedUpstream(SMALL).resume());
        try (var client = this.connect()) {
            client.get(path);
            client.response().assertVerified(SMALL);
            this.awaitHandled();
            client.request("GET", path, "Range: bytes=10-19");
            client.response().assertPart(SMALL, 10, 20);
            this.awaitHandled();
            final var verified = Capture.ofContent(Map.of("etag", Capture.tag(SMALL)));
            client.request("GET", path, "If-None-Match: " + Capture.tag(SMALL));
            assertEquals(verified, client.head().headers());
            this.awaitHandled();
            client.request("HEAD", path);
            verified.putAll(Map.of("accept-ranges", "bytes", "content-length", Integer.toString(SMALL.length)));
            assertEquals(verified, client.head().headers());
        }
        this.assertLogged(0);
    }

    @Test
    void answersWithoutContentCarryNothingAgainstActiveContent() throws Exception {
        final var path = this.serveUnguarded(new PausedUpstream(SMALL).resume());
        try (var client = this.connect()) {
            client.get(path);
            client.response();
            this.awaitHandled();
            client.request("GET", path, "Range: bytes=1024-");
            assertEquals(Map.of("content-range", "bytes */1024", "content-length", "0"), client.head().headers());
            this.awaitHandled();
            client.get(this.serveUnguarded(Fault.CORRUPT.upstream(SMALL).resume()));
            assertEquals(BAD_GATEWAY, client.response().raw());
            client.get(this.serveUnguarded(() -> {
                throw FillException.notFound("gone");
            }));
            assertEquals(NOT_FOUND, client.response().raw());
        }
        this.assertLogged(1);
    }

    @Test
    void notFoundIsTheAnswerForContentThatDoesNotExist() throws Exception {
        final var unserved = this.handle(context -> {
            UNGUARDED.forEach(context.response()::putHeader);
            FillResponder.refuse(context, Status.NOT_FOUND);
        });
        final var missing = this.serve(this.fills, () -> {
            throw FillException.notFound("gone");
        });
        try (var client = this.connect()) {
            client.get(missing);
            final var sent = client.response().raw();
            assertEquals(NOT_FOUND, sent);
            client.get(unserved);
            assertEquals(sent, client.response().raw());
            client.request("HEAD", unserved);
            assertEquals(headOf(sent), client.head().raw());
        }
        this.assertLogged(0);
    }

    /** A fill that finds no place has failed, which is logged. A request that finds none is only told to come again. */
    @ParameterizedTest
    @CsvSource({ "1, 9, 1", "9, 1, 0" })
    void reachedLimitIsUnavailable(final int places, final int readers, final int logged) throws Exception {
        final var limited = this.fills(this.index, places, readers);
        final var upstream = new PausedUpstream(LARGE);
        final var refused = this.serve(limited, new PausedUpstream(SMALL).resume());
        try (var first = this.connect(); var second = this.connect()) {
            first.get(this.serve(limited, upstream));
            first.head();
            second.get(refused);
            assertEquals(UNAVAILABLE, second.response().raw());
            upstream.resume();
            first.rest().assertComplete(LARGE);
            this.awaitHandled();
            this.awaitHandled();
            second.get(refused);
            second.response().assertVerified(SMALL);
        }
        this.assertLogged(logged);
    }

    @Test
    void deniedPathIsForbiddenForGetAndHead() throws Exception {
        final var resource = resource();
        final var denying = this
                .denying(new DenyRules(Set.of(), Map.of(resource.key().repository(), Set.of(resource.key().path()))));
        final var upstream = new PausedUpstream(SMALL).resume();
        final var path = this.serve(denying, resource, upstream, new FillLog(), Map.of());
        try (var client = this.connect()) {
            client.get(path);
            assertEquals(FORBIDDEN, client.response().raw());
            client.request("GET", path, "If-None-Match: " + Capture.tag(SMALL));
            assertEquals(FORBIDDEN, client.response().raw());
            client.request("HEAD", path, "If-None-Match: " + Capture.tag(SMALL));
            assertEquals(headOf(FORBIDDEN), client.head().raw());
        }
        assertEquals(0, upstream.fetches());
        // All three were refused by one rule.
        this.assertLogged(1);
    }

    /** The upstream announces no digest, so the response begins, and the refusal comes at the end. */
    @Test
    void largeDeniedContentIsCutOff() throws Exception {
        final var sha256 = new Digest(DigestAlgorithm.SHA256, Capture.tag(LARGE).replace("\"", ""));
        final var denying = this.denying(new DenyRules(Set.of(sha256), Map.of()));
        final var upstream = new PausedUpstream(LARGE).withoutDigest();
        try (var client = this.connect()) {
            final var unchecked = new Resource(resource().key(), Optional.empty(), Verification.UNVERIFIED);
            client.get(this.serve(denying, unchecked, upstream, new FillLog(), Map.of()));
            client.head();
            upstream.resume();
            client.untilClosed().assertCutOffWithin(LARGE);
        }
        this.assertLogged(1);
    }

    @ParameterizedTest
    @CsvSource({ "MD5, MD5", "SHA1, SHA-1", "SHA256, SHA-256", "SHA512, SHA-512" })
    void checksumOfTheContentIsSentInsteadOfIt(final DigestAlgorithm algorithm, final String jcaName) throws Exception {
        final var upstream = new PausedUpstream(SMALL).type("a/upstream").resume();
        final var path = this.serveChecksum(this.fills, resource(), upstream, algorithm);
        final var checksum = checksum(jcaName, SMALL);
        try (var client = this.connect()) {
            client.get(path);
            final var got = client.response();
            assertChecksum(got, checksum);
            this.awaitHandled();
            client.request("HEAD", path, "Range: bytes=0-9");
            final var head = client.head();
            assertEquals(got.status(), head.status());
            assertEquals(got.headers(), head.headers());
            this.awaitHandled();
            // Were there a body, it would come before this response.
            client.request("GET", path, "If-None-Match: " + Capture.tag(checksum));
            final var unchanged = client.head();
            assertEquals("HTTP/1.1 304 Not Modified", unchanged.status());
            assertEquals(Capture.ofContent(Map.of("etag", Capture.tag(checksum), "content-type", "text/plain")),
                    unchanged.headers());
            this.awaitHandled();
            client.request("GET", path, "Range: bytes=4-11");
            final var part = client.response();
            assertEquals("HTTP/1.1 206 Partial Content", part.status());
            assertEquals("bytes 4-11/" + checksum.length, part.headers().get("content-range"));
            assertEquals(new String(checksum, 4, 8, StandardCharsets.US_ASCII), part.body());
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** It arrives in several chunks, and HEAD needs all of it too. */
    @ParameterizedTest
    @ValueSource(strings = { "GET", "HEAD" })
    void checksumOfLargeMissingContentIsThatOfAllOfIt(final String method) throws Exception {
        final var upstream = new PausedUpstream(LARGE).resume();
        try (var client = this.connect()) {
            client.request(method, this.serveChecksum(this.fills, resource(), upstream, DigestAlgorithm.SHA1));
            final var checksum = checksum("SHA-1", LARGE);
            final var head = client.head();
            assertEquals("HTTP/1.1 200 OK", head.status());
            assertEquals(Capture.tag(checksum), head.headers().get("etag"));
            if ("GET".equals(method)) {
                assertChecksum(client.rest(), checksum);
            }
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    @Test
    void checksumOfContentThatNeedsTokenIsForNoSharedCache() throws Exception {
        final var resource = resource();
        final var grant = tokenGrant(resource);
        final var responder = new FillResponder(this.fills, new FillLog());
        final var upstream = new PausedUpstream(SMALL).resume();
        final var path = this
                .handle(context -> responder.sendChecksum(context, grant, resource, upstream, DigestAlgorithm.SHA256));
        try (var client = this.connect()) {
            client.get(path);
            assertEquals("private", client.response().headers().get("cache-control"));
        }
        this.assertLogged(0);
    }

    /** Also where the content is refused only at its end, long after a GET of it would have begun. */
    @Test
    void refusedChecksumHasTheStatusOfTheContent() throws Exception {
        final var denied = resource();
        final var sha256 = new Digest(DigestAlgorithm.SHA256, Capture.tag(LARGE).replace("\"", ""));
        final var denying = this
                .denying(new DenyRules(Set.of(sha256), Map.of(denied.key().repository(), Set.of(denied.key().path()))));
        final var limited = this.fills(this.index, 1, 9);
        final var blocking = new PausedUpstream(LARGE);
        final var unchecked = new Resource(resource().key(), Optional.empty(), Verification.UNVERIFIED);
        try (var client = this.connect(); var first = this.connect()) {
            client.get(this.serveChecksum(this.fills, resource(), () -> {
                throw FillException.notFound("gone");
            }, DigestAlgorithm.SHA1));
            assertEquals(NOT_FOUND, client.response().raw());
            client.get(this.serveChecksum(denying, denied, new PausedUpstream(SMALL).resume(), DigestAlgorithm.SHA1));
            assertEquals(FORBIDDEN, client.response().raw());
            client.get(this.serveChecksum(denying, unchecked, new PausedUpstream(LARGE).withoutDigest().resume(),
                    DigestAlgorithm.SHA1));
            assertEquals(FORBIDDEN, client.response().raw());
            for (final var upstream : List.of(Fault.CORRUPT.upstream(LARGE),
                    Fault.CORRUPT.upstream(LARGE).withoutLength())) {
                client.get(this.serveChecksum(this.fills, resource(), upstream.resume(), DigestAlgorithm.SHA1));
                assertEquals(BAD_GATEWAY, client.response().raw());
            }
            client.request("HEAD", this.serveChecksum(this.fills, resource(), Fault.CORRUPT.upstream(SMALL).resume(),
                    DigestAlgorithm.SHA1));
            assertEquals(headOf(BAD_GATEWAY), client.head().raw());
            first.get(this.serve(limited, blocking));
            first.head();
            client.get(
                    this.serveChecksum(limited, resource(), new PausedUpstream(SMALL).resume(), DigestAlgorithm.SHA1));
            assertEquals(UNAVAILABLE, client.response().raw());
            blocking.resume();
            first.rest().assertComplete(LARGE);
        }
        // All but the 404, each once.
        this.assertLogged(6);
        OpenFiles.assertNoneIn(this.root);
    }

    /** The file loses most of itself as it is published, before the reader got its end. */
    @Test
    void checksumOfDamagedFileIsRefusedAndLoggedOnce() throws Exception {
        final var damaging = (CacheIndex) Proxy.newProxyInstance(Thread.currentThread().getContextClassLoader(),
                new Class<?>[] { CacheIndex.class }, (proxy, method, arguments) -> {
                    if ("publish".equals(method.getName())) {
                        this.truncateStored();
                    }
                    return method.invoke(this.index, arguments);
                });
        try (var client = this.connect()) {
            client.get(this.serveChecksum(this.fills(damaging, 9, 1), resource(), new PausedUpstream(LARGE).resume(),
                    DigestAlgorithm.SHA1));
            assertEquals(BAD_GATEWAY, client.response().raw());
        }
        this.assertLogged(1);
        assertTrue(this.log.entries().getFirst().contains("EOFException"), () -> this.log.entries().toString());
        OpenFiles.assertNoneIn(this.root);
    }

    /** A file that is gone is fetched again, which fails here. */
    @Test
    void checksumOfMissingFileThatCannotBeFetchedAgainIsRefused() throws Exception {
        final var resource = resource();
        try (var client = this.connect()) {
            this.store(client,
                    this.serve(this.fills, resource, new PausedUpstream(SMALL).resume(), new FillLog(), Map.of()),
                    SMALL);
            this.deleteStored();
            client.get(this.serveChecksum(this.fills, resource, () -> {
                throw new UpstreamUnavailableException("upstream.example: 503");
            }, DigestAlgorithm.SHA1));
            assertEquals(BAD_GATEWAY, client.response().raw());
        }
        this.assertLogged(1);
    }

    /** The content never ends, so only the disconnect can end the request. */
    @Test
    void clientThatLeavesEndsTheWaitForTheChecksum() throws Exception {
        final var upstream = new PausedUpstream(LARGE);
        final var path = this.serveChecksum(this.fills, resource(), upstream, DigestAlgorithm.SHA1);
        final Handling waiting;
        try (var leaving = this.connect()) {
            leaving.get(path);
            waiting = this.handlings.take();
            await(() -> upstream.fetches() == 1 && waiting.thread().getState() == Thread.State.WAITING);
        }
        waiting.thread().join();
        upstream.resume();
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** Were the request made, the handler would not get to refuse it. */
    @Test
    void checksumNeedsGrantForTheRepository() throws Exception {
        final var responder = new FillResponder(this.fills, new FillLog());
        final var upstream = new PausedUpstream(SMALL).resume();
        final var path = this.handle(context -> {
            try {
                responder.sendChecksum(context, grant(resource()), resource(), upstream, DigestAlgorithm.SHA1);
            } catch (final IllegalArgumentException e) {
                FillResponder.refuse(context, Status.NOT_FOUND);
            }
        });
        try (var client = this.connect()) {
            client.get(path);
            assertEquals(NOT_FOUND, client.response().raw());
        }
        assertEquals(0, upstream.fetches());
        this.assertLogged(0);
    }

    private String serveChecksum(final CacheFills cache, final Resource resource, final ContentSource upstream,
            final DigestAlgorithm algorithm) {
        final var responder = new FillResponder(cache, new FillLog());
        return this.handle(context -> responder.sendChecksum(context, grant(resource), resource, upstream, algorithm));
    }

    /** The checksum file's content, made without the code under test. */
    private static byte[] checksum(final String jcaName, final byte[] content) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance(jcaName).digest(content))
                .getBytes(StandardCharsets.US_ASCII);
    }

    /** A 200 with the header fields of verified content and its type. */
    private static void assertChecksum(final Capture response, final byte[] checksum) {
        response.assertVerified(checksum, Map.of("content-type", "text/plain"));
    }

    private CacheFills denying(final DenyRules rules) throws IOException {
        return new CacheFills(
                BlobStore.open(this.root, this.index, new StoreLimits(Long.MAX_VALUE, Map.of(), 0), rules),
                FillLimits.of(Downloads.DEFAULTS), new FillLog(),
                task -> this.fillThreads.add(Thread.startVirtualThread(task)));
    }

    /** A reserve that no disk can satisfy, so the disk counts as full. */
    @Test
    void fullStoreIsUnavailable() throws Exception {
        final var full = new CacheFills(
                BlobStore.open(this.root, this.index, new StoreLimits(Long.MAX_VALUE, Map.of(), Long.MAX_VALUE),
                        NO_RULES),
                FillLimits.of(Downloads.DEFAULTS), new FillLog(),
                task -> this.fillThreads.add(Thread.startVirtualThread(task)));
        try (var client = this.connect()) {
            client.get(this.serve(full, new PausedUpstream(SMALL).resume()));
            assertEquals(UNAVAILABLE, client.response().raw());
        }
        this.assertLogged(1);
        assertTrue(this.log.entries().getFirst().contains("StoreFullException"), () -> this.log.entries().toString());
    }

    @Test
    void unreadableIndexGivesBadGatewayAndIsLoggedOnce() throws Exception {
        // A pool of its own, closed only once the store has read the index to open.
        final var pool = AgroalDataSource.from(this.dataSource.getConfiguration());
        final var cache = this.fills(new JdbcCacheIndex(pool), 9, 9);
        pool.close();
        final var upstream = new PausedUpstream(SMALL);
        try (var client = this.connect()) {
            client.get(this.serve(cache, upstream));
            assertEquals(BAD_GATEWAY, client.response().raw());
        }
        assertEquals(0, upstream.fetches());
        this.assertLogged(1);
    }

    @Test
    void damagedFileIsCutOffAndLoggedOnce() throws Exception {
        final var path = this.serveDamaged(new FillLog());
        try (var client = this.connect()) {
            client.get(path);
            client.head();
            client.untilClosed().assertStoredCutOff(LARGE, 0, LARGE.length);
        }
        this.assertLogged(1);
    }

    @Test
    void damagedPartIsCutOff() throws Exception {
        final var path = this.serveDamaged(new FillLog());
        try (var client = this.connect()) {
            client.request("GET", path, "Range: bytes=50000-199999");
            client.head();
            client.untilClosed().assertStoredCutOff(LARGE, 50_000, 200_000);
        }
        this.assertLogged(1);
    }

    /** The interrupt comes while the thread waits for its client, and shows when it reads on from the stored file. */
    @Test
    void interruptCutsTheResponseOffAndIsLogged() throws Exception {
        final var content = randomBytes(16 << 20);
        final var path = this.serve(this.fills, new PausedUpstream(content).resume());
        try (var client = this.connect()) {
            client.get(path);
            client.response().assertComplete(content);
            this.awaitHandled();
            client.get(path);
            client.head();
            final var stalled = this.handlings.take();
            await(() -> takesNoMore(stalled));
            stalled.thread().interrupt();
            client.untilClosed().assertStoredCutOff(content, 0, content.length);
            stalled.thread().join();
        }
        this.assertLogged(1);
        assertTrue(this.log.entries().getFirst().contains("ClosedByInterruptException"),
                () -> this.log.entries().toString());
    }

    /** Quarkus can end the response as soon as it has the thread back, so the connection must be closed by then. */
    @Test
    void keepsTheThreadUntilTheConnectionIsClosed() throws Exception {
        final var closing = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        // The responder reports the damage on its own thread, just before it closes the connection.
        final var path = this.serveDamaged((key, cause) -> {
            final var blocked = new CountDownLatch(1);
            Vertx.currentContext().runOnContext(nothing -> {
                blocked.countDown();
                await(release);
            });
            await(blocked);
            closing.countDown();
        });
        try (var client = this.connect()) {
            try {
                client.get(path);
                client.head();
                closing.await();
                final var thread = this.handlings.take().thread();
                await(() -> thread.getState() == Thread.State.WAITING || !thread.isAlive());
                assertTrue(thread.isAlive());
            } finally {
                release.countDown();
            }
            client.untilClosed().assertStoredCutOff(LARGE, 0, LARGE.length);
        }
    }

    /** The defect here is the caller's, which began the response itself. */
    @Test
    void defectCutsTheResponseOffAndClosesTheReader() throws Exception {
        final var responder = new FillResponder(this.fills, new FillLog());
        final var upstream = new PausedUpstream(SMALL).resume();
        try (var client = this.connect()) {
            client.get(this.handle(context -> {
                context.response().putHeader("Content-Length", "9").write("begun").toCompletionStage()
                        .toCompletableFuture().join();
                final var resource = resource();
                responder.send(context, grant(resource), resource, upstream, Map.of());
            }));
            client.head();
            client.untilClosed().assertCutOff();
        }
        this.awaitHandled();
        // The end of the request gives back the reader's place too, so only the open file shows a reader left open.
        OpenFiles.assertNoneIn(this.root);
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, new PausedUpstream(SMALL).resume()));
            client.response().assertVerified(SMALL);
        }
    }

    @Test
    void grantForAnotherRepositoryIsRefusedBeforeAnythingIsDone() throws Exception {
        final var responder = new FillResponder(this.fills, new FillLog());
        final var upstream = new PausedUpstream(SMALL).resume();
        final var thrown = new LinkedBlockingQueue<String>();
        try (var client = this.connect()) {
            client.get(this.handle(context -> {
                final var other = grant(resource());
                thrown.add(assertThrows(IllegalArgumentException.class,
                        () -> responder.send(context, other, resource(), upstream, Map.of())).getMessage());
                thrown.add(assertThrows(IllegalArgumentException.class,
                        () -> responder.read(context, other, resource(), upstream)).getMessage());
                thrown.add(assertThrows(IllegalArgumentException.class,
                        () -> responder.read(context, other, resource(), upstream, InputStream::read)).getMessage());
                thrown.add(assertThrows(IllegalArgumentException.class,
                        () -> responder.sendStored(context, other, resource(), Map.of())).getMessage());
                FillResponder.refuse(context, Status.NOT_FOUND);
            }));
            assertEquals(NOT_FOUND, client.response().raw());
        }
        assertEquals(Collections.nCopies(4, "The grant does not cover this resource"), List.copyOf(thrown));
        assertEquals(0, upstream.fetches());
        this.assertLogged(0);
    }

    /** The request then sends another resource, for which there is only room if the reader was closed. */
    @Test
    void readGivesTheContentAndLeavesTheResponseUntouched() throws Exception {
        final var content = randomBytes(64 << 10);
        final var upstream = new PausedUpstream(content).resume();
        final var resource = resource();
        final var responder = new FillResponder(this.fills, new FillLog());
        final var results = new LinkedBlockingQueue<byte[]>();
        final var echo = this.handle(context -> {
            results.add(responder.read(context, grant(resource), resource, upstream).orElseThrow());
            context.response().end("untouched");
        });
        final var next = resource();
        final var thenSends = this.handle(context -> {
            results.add(responder.read(context, grant(resource), resource, upstream).orElseThrow());
            responder.send(context, grant(next), next, new PausedUpstream(SMALL).resume(), Map.of());
        });
        try (var client = this.connect()) {
            client.get(echo);
            final var response = client.response();
            assertEquals(Map.of("content-length", "9"), response.headers());
            assertEquals("untouched", response.body());
            assertArrayEquals(content, results.take());
            this.awaitHandled();
            client.request("HEAD", echo);
            assertEquals("HTTP/1.1 200 OK", client.head().status());
            assertArrayEquals(content, results.take());
            this.awaitHandled();
            client.get(thenSends);
            client.response().assertVerified(SMALL);
            assertArrayEquals(content, results.take());
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    @Test
    void readRefusesAsSendDoes() throws Exception {
        final var limited = this.fills(this.index, 9, 1);
        final var denied = resource();
        final var denying =
                this.denying(new DenyRules(Set.of(), Map.of(denied.key().repository(), Set.of(denied.key().path()))));
        final var results = new LinkedBlockingQueue<Optional<byte[]>>();
        final var missing = this.read(this.fills, resource(), () -> {
            throw FillException.notFound("gone");
        }, results);
        final var forbidden = this.read(denying, denied, new PausedUpstream(SMALL).resume(), results);
        final var corrupt = this.read(this.fills, resource(), Fault.CORRUPT.upstream(SMALL).resume(), results);
        final var busy = this.read(limited, resource(), new PausedUpstream(SMALL).resume(), results);
        final var upstream = new PausedUpstream(LARGE);
        try (var first = this.connect(); var client = this.connect()) {
            for (final var refusal : List.of(Map.entry(missing, NOT_FOUND), Map.entry(forbidden, FORBIDDEN),
                    Map.entry(corrupt, BAD_GATEWAY))) {
                client.get(refusal.getKey());
                assertEquals(refusal.getValue(), client.response().raw());
                assertEquals(Optional.empty(), results.take());
            }
            first.get(this.serve(limited, upstream));
            first.head();
            client.get(busy);
            assertEquals(UNAVAILABLE, client.response().raw());
            assertEquals(Optional.empty(), results.take());
            upstream.resume();
            first.rest().assertComplete(LARGE);
        }
        // The denial and the corrupt content.
        this.assertLogged(2);
    }

    /** The reader is closed although the content is not read, or the next request would find no room. */
    @Test
    void readRefusesContentOverTheLimit() throws Exception {
        final var resource = resource();
        final var upstream = new PausedUpstream(randomBytes((64 << 10) + 1)).resume();
        final var responder = new FillResponder(this.fills, new FillLog());
        final var thrown = new LinkedBlockingQueue<String>();
        final var path = this.handle(context -> {
            thrown.add(assertThrows(IllegalArgumentException.class,
                    () -> responder.read(context, grant(resource), resource, upstream)).getMessage());
            FillResponder.refuse(context, Status.NOT_FOUND);
        });
        try (var client = this.connect()) {
            for (var i = 0; i < 2; i++) {
                client.get(path);
                assertEquals(NOT_FOUND, client.response().raw());
                assertEquals("Content of 65537 bytes is not read whole", thrown.take());
                this.awaitHandled();
            }
        }
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** As {@link #clientThatLeavesBeforeTheFirstByteEndsTheWait}. */
    @Test
    void readEndsWhenItsClientLeaves() throws Exception {
        final var cache = this.fills(this.index, 9, 1, 1, 0);
        final var upstream = new PausedUpstream(SMALL).silent().withoutLength();
        final var results = new LinkedBlockingQueue<Optional<byte[]>>();
        final var path = this.read(cache, resource(), upstream, results);
        try (var leaving = this.connect()) {
            leaving.get(path);
            await(() -> upstream.fetches() == 1);
        }
        assertEquals(Optional.empty(), results.take());
        this.awaitHandled();
        upstream.resume();
        this.assertLogged(1);
        assertTrue(this.log.entries().getFirst().contains("Given up"), () -> this.log.entries().toString());
    }

    @Test
    void readOnClosedConnectionFetchesNothing() throws Exception {
        final var responder = new FillResponder(this.fills, new FillLog());
        final var upstream = new PausedUpstream(SMALL).resume();
        final var entered = new CountDownLatch(1);
        final var result = new CompletableFuture<Optional<byte[]>>();
        try (var client = this.connect()) {
            client.get(this.handle(context -> {
                entered.countDown();
                await(() -> context.response().closed());
                final var resource = resource();
                result.complete(responder.read(context, grant(resource), resource, upstream));
            }));
            entered.await();
        }
        this.awaitHandled();
        assertEquals(Optional.empty(), result.join());
        assertEquals(0, upstream.fetches());
        this.assertLogged(0);
    }

    @Test
    void storedContentIsSentAsBySend() throws Exception {
        final var resource = resource();
        this.storeNow(resource, LARGE);
        final var answers = new LinkedBlockingQueue<Boolean>();
        final var path = this.sendStored(this.fills, resource, answers, Map.of("Cache-Control", "public"));
        final var caching = Map.of("cache-control", "public");
        try (var client = this.connect()) {
            client.get(path);
            client.response().assertVerified(LARGE, caching);
            assertTrue(answers.take());
            this.awaitHandled();
            client.request("HEAD", path);
            final var headers = Capture.ofContent(Map.of("content-length", Integer.toString(LARGE.length), "etag",
                    Capture.tag(LARGE), "accept-ranges", "bytes"));
            headers.putAll(caching);
            assertEquals(headers, client.head().headers());
            assertTrue(answers.take());
            this.awaitHandled();
            client.request("GET", path, "Range: bytes=100-199");
            final var part = client.response();
            assertEquals("HTTP/1.1 206 Partial Content", part.status());
            assertEquals("bytes 100-199/" + LARGE.length, part.headers().get("content-range"));
            assertArrayEquals(Arrays.copyOfRange(LARGE, 100, 200), part.body().getBytes(StandardCharsets.ISO_8859_1));
            assertTrue(answers.take());
            this.awaitHandled();
            client.request("GET", path, "If-None-Match: " + Capture.tag(LARGE));
            assertEquals("HTTP/1.1 304 Not Modified", client.head().status());
            assertTrue(answers.take());
        }
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** The handler ends a response of its own after a miss, so it has to find the response as it was. */
    @Test
    void missingContentIsNeitherAnsweredNorFetched() throws Exception {
        final var answers = new LinkedBlockingQueue<Boolean>();
        final var path = this.sendStored(this.fills, resource(), answers, Map.of("Cache-Control", "public"));
        try (var client = this.connect()) {
            client.get(path);
            final var response = client.response();
            assertEquals("HTTP/1.1 200 OK", response.status());
            assertEquals(Map.of("content-length", "6"), response.headers());
            assertEquals("missed", response.body());
            assertEquals(false, answers.take());
        }
        this.assertLogged(0);
        assertTrue(this.fillThreads.isEmpty());
    }

    @Test
    void sendAnswersAfterMiss() throws Exception {
        final var resource = resource();
        final var upstream = new PausedUpstream(SMALL).resume();
        final var responder = new FillResponder(this.fills, new FillLog());
        final var path = this.handle(context -> {
            if (!responder.sendStored(context, grant(resource), resource, Map.of())) {
                responder.send(context, grant(resource), resource, upstream, Map.of());
            }
        });
        try (var client = this.connect()) {
            for (var i = 0; i < 2; i++) {
                client.get(path);
                client.response().assertVerified(SMALL);
                this.awaitHandled();
            }
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
    }

    @Test
    void staleContentIsNotSentAsStored() throws Exception {
        final var resource = new Resource(resource().key(),
                Optional.of(new Freshness(Duration.ZERO, Duration.ofDays(1), false)), Verification.VERIFIED);
        this.storeNow(resource, SMALL);
        final var answers = new LinkedBlockingQueue<Boolean>();
        try (var client = this.connect()) {
            client.get(this.sendStored(this.fills, resource, answers, Map.of()));
            assertEquals("missed", client.response().body());
            assertEquals(false, answers.take());
        }
        this.assertLogged(0);
    }

    @Test
    void storedContentOfDeniedPathIsForbidden() throws Exception {
        final var resource = resource();
        this.storeNow(resource, SMALL);
        final var denying = this
                .denying(new DenyRules(Set.of(), Map.of(resource.key().repository(), Set.of(resource.key().path()))));
        final var answers = new LinkedBlockingQueue<Boolean>();
        try (var client = this.connect()) {
            client.get(this.sendStored(denying, resource, answers, Map.of()));
            assertEquals(FORBIDDEN, client.response().raw());
            assertTrue(answers.take());
        }
        this.assertLogged(1);
    }

    @Test
    void unreadableIndexOfStoredContentGivesBadGateway() throws Exception {
        final var pool = AgroalDataSource.from(this.dataSource.getConfiguration());
        final var cache = this.fills(new JdbcCacheIndex(pool), 9, 9);
        pool.close();
        final var answers = new LinkedBlockingQueue<Boolean>();
        try (var client = this.connect()) {
            client.get(this.sendStored(cache, resource(), answers, Map.of()));
            assertEquals(BAD_GATEWAY, client.response().raw());
            assertTrue(answers.take());
        }
        this.assertLogged(1);
    }

    /** The file goes where the request is tied to the HTTP request: after the look-up and before the opening. */
    @Test
    void storedContentEvictedBeforeItIsOpenedIsUnavailable() throws Exception {
        final var resource = resource();
        this.storeNow(resource, SMALL);
        final var responder = new FillResponder(this.fills, new FillLog());
        final var path = this.handle(context -> {
            final var evicting = (RoutingContext) Proxy.newProxyInstance(Thread.currentThread().getContextClassLoader(),
                    new Class<?>[] { RoutingContext.class }, (proxy, method, arguments) -> {
                        if ("addEndHandler".equals(method.getName())) {
                            this.deleteStored();
                        }
                        return method.invoke(context, arguments);
                    });
            responder.sendStored(evicting, grant(resource), resource, Map.of());
        });
        try (var client = this.connect()) {
            client.get(path);
            assertEquals(UNAVAILABLE, client.response().raw());
        }
        this.assertLogged(1);
    }

    @Test
    void storedContentWithoutPlaceForItsReaderIsUnavailable() throws Exception {
        final var resource = resource();
        this.storeNow(resource, SMALL);
        final var upstream = new PausedUpstream(LARGE);
        final var answers = new LinkedBlockingQueue<Boolean>();
        try (var first = this.connect(); var client = this.connect()) {
            first.get(this.serve(this.fills, upstream));
            first.head();
            client.get(this.sendStored(this.fills, resource, answers, Map.of()));
            assertEquals(UNAVAILABLE, client.response().raw());
            assertTrue(answers.take());
            upstream.resume();
            first.rest().assertComplete(LARGE);
        }
        this.assertLogged(0);
    }

    @Test
    void storedContentIsNotOpenedForClientThatLeft() throws Exception {
        final var resource = resource();
        this.storeNow(resource, SMALL);
        final var responder = new FillResponder(this.fills, new FillLog());
        final var entered = new CountDownLatch(1);
        final var answered = new CompletableFuture<Boolean>();
        try (var client = this.connect()) {
            client.get(this.handle(context -> {
                entered.countDown();
                await(() -> context.response().closed());
                answered.complete(responder.sendStored(context, grant(resource), resource, Map.of()));
            }));
            entered.await();
        }
        this.awaitHandled();
        assertTrue(answered.join());
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** Once while it arrives and once from the store. The request then sends another resource. */
    @Test
    void documentOfAnySizeIsReadAsStream() throws Exception {
        final var resource = resource();
        final var upstream = new PausedUpstream(LARGE).resume();
        final var next = resource();
        final var responder = new FillResponder(this.fills, new FillLog());
        final var results = new LinkedBlockingQueue<byte[]>();
        final var path = this.handle(context -> {
            results.add(responder.read(context, grant(resource), resource, upstream, content -> {
                final var whole = new ByteArrayOutputStream();
                assertEquals(0, content.read(new byte[1], 0, 0));
                whole.write(content.read());
                content.close();
                content.transferTo(whole);
                assertEquals(-1, content.read());
                return whole.toByteArray();
            }).orElseThrow());
            responder.send(context, grant(next), next, new PausedUpstream(SMALL).resume(), Map.of());
        });
        try (var client = this.connect()) {
            for (var i = 0; i < 2; i++) {
                client.get(path);
                client.response().assertVerified(SMALL);
                assertArrayEquals(LARGE, results.take());
                this.awaitHandled();
            }
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** The content turns out to be broken only after the reading returned. */
    @Test
    void resultOfDocumentThatIsBrokenAtItsEndIsNotUsed() throws Exception {
        final var upstream = Fault.CORRUPT.upstream(LARGE);
        final var results = new LinkedBlockingQueue<Optional<Integer>>();
        try (var client = this.connect()) {
            client.get(this.readStream(resource(), upstream, content -> {
                final var first = content.read();
                upstream.resume();
                return first;
            }, results));
            assertEquals(BAD_GATEWAY, client.response().raw());
        }
        assertEquals(Optional.empty(), results.take());
        this.assertLogged(1);
        assertTrue(this.log.entries().getFirst().contains("UntrustedContentException"),
                () -> this.log.entries().toString());
    }

    /** Whatever the reading throws, also what is a refusal when it comes from a fill. */
    @Test
    void failureOfTheReadingIsBadGateway() throws Exception {
        final var results = new LinkedBlockingQueue<Optional<Integer>>();
        try (var client = this.connect()) {
            client.get(this.readStream(resource(), new PausedUpstream(SMALL).resume(), content -> {
                throw FillException.notFound("no such artifact");
            }, results));
            assertEquals(BAD_GATEWAY, client.response().raw());
        }
        assertEquals(Optional.empty(), results.take());
        this.assertLogged(1);
        assertTrue(this.log.entries().getFirst().contains("no such artifact"), () -> this.log.entries().toString());
    }

    @Test
    void defectOfTheReadingLeavesAsItIs() throws Exception {
        final var resource = resource();
        final var responder = new FillResponder(this.fills, new FillLog());
        final var defect = new IllegalStateException("a defect");
        final var thrown = new LinkedBlockingQueue<Throwable>();
        final var path = this.handle(context -> {
            thrown.add(assertThrows(IllegalStateException.class, () -> responder.read(context, grant(resource),
                    resource, new PausedUpstream(SMALL).resume(), content -> {
                        throw defect;
                    })));
            // There is room for one reader, so this shows that the reading's was closed.
            responder.send(context, grant(resource), resource, new PausedUpstream(SMALL).resume(), Map.of());
        });
        try (var client = this.connect()) {
            client.get(path);
            client.response().assertVerified(SMALL);
        }
        assertEquals(defect, thrown.take());
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** Whatever the reading makes of a failed read, the failure of the content is what counts. */
    @ParameterizedTest
    @EnumSource(Handled.class)
    void damagedDocumentIsReportedWhateverTheReadingMakesOfIt(final Handled handled) throws Exception {
        final var resource = resource();
        this.storeNow(resource, LARGE);
        final var results = new LinkedBlockingQueue<Optional<String>>();
        try (var client = this.connect()) {
            client.get(this.readStream(resource, new PausedUpstream(LARGE), content -> {
                this.truncateStored();
                try {
                    content.readAllBytes();
                } catch (final IOException e) {
                    handled.handle(e);
                }
                return "found";
            }, results));
            assertEquals(BAD_GATEWAY, client.response().raw());
        }
        assertEquals(Optional.empty(), results.take());
        this.assertLogged(1);
        assertTrue(this.log.entries().getFirst().contains("EOFException"), () -> this.log.entries().toString());
        OpenFiles.assertNoneIn(this.root);
    }

    /** The content never ends, so only the disconnect can end the reading, which is no failure. */
    @Test
    void readingEndsWhenItsClientLeaves() throws Exception {
        final var upstream = new PausedUpstream(LARGE);
        final var results = new LinkedBlockingQueue<Optional<Integer>>();
        final var reading = new CountDownLatch(1);
        final var path = this.readStream(resource(), upstream, content -> {
            reading.countDown();
            return content.readAllBytes().length;
        }, results);
        try (var leaving = this.connect()) {
            leaving.get(path);
            reading.await();
        }
        assertEquals(Optional.empty(), results.take());
        this.awaitHandled();
        upstream.resume();
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** Stored content never makes a read wait, so nothing else would end the reading. */
    @Test
    void readingOfStoredDocumentEndsWhenItsClientLeaves() throws Exception {
        final var resource = resource();
        this.storeNow(resource, LARGE);
        final var responder = new FillResponder(this.fills, new FillLog());
        final var results = new LinkedBlockingQueue<Optional<Integer>>();
        final var reading = new CountDownLatch(1);
        try (var leaving = this.connect()) {
            leaving.get(this.handle(context -> results
                    .add(responder.read(context, grant(resource), resource, new PausedUpstream(LARGE), content -> {
                        reading.countDown();
                        await(() -> context.response().closed());
                        return content.readAllBytes().length;
                    }))));
            reading.await();
        }
        assertEquals(Optional.empty(), results.take());
        this.awaitHandled();
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    @Test
    void contentIsPublishedAlthoughItsClientLeft() throws Exception {
        final var upstream = new PausedUpstream(LARGE);
        final var path = this.serve(this.fills, upstream);
        try (var leaving = this.connect()) {
            leaving.get(path);
            leaving.head();
        }
        upstream.resume();
        this.awaitHandled();
        try (var client = this.connect()) {
            client.get(path);
            client.response().assertComplete(LARGE);
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
    }

    @Test
    void clientThatStoppedReadingFreesItsPlaceWhenItLeaves() throws Exception {
        final var content = randomBytes(16 << 20);
        final var path = this.serve(this.fills, new PausedUpstream(content).resume());
        final Handling stalled;
        try (var client = this.connect()) {
            client.get(path);
            client.head();
            stalled = this.handlings.take();
            await(() -> takesNoMore(stalled));
            assertTrue(stalled.thread().isAlive());
        }
        stalled.thread().join();
        assertTrue(stalled.request().response().bytesWritten() < content.length);
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
        try (var client = this.connect()) {
            client.get(path);
            client.response().assertVerified(content);
        }
        this.assertLogged(0);
    }

    /** Nothing is read from the upstream while the request waits, so only the disconnect can end that wait. */
    @Test
    void clientThatLeavesBeforeTheFirstByteEndsTheWait() throws Exception {
        final var cache = this.fills(this.index, 9, 1, 1, 0);
        final var upstream = new PausedUpstream(SMALL).silent().withoutLength();
        final var path = this.serve(cache, upstream);
        try (var leaving = this.connect()) {
            leaving.get(path);
            await(() -> upstream.fetches() == 1);
        }
        this.awaitHandled();
        upstream.resume();
        this.assertLogged(1);
        assertTrue(this.log.entries().getFirst().contains("Given up"), () -> this.log.entries().toString());
        try (var client = this.connect()) {
            client.get(this.serve(cache, new PausedUpstream(SMALL).resume()));
            client.response().assertVerified(SMALL);
        }
    }

    @Test
    void requestOnClosedConnectionFetchesNothing() throws Exception {
        final var responder = new FillResponder(this.fills, new FillLog());
        final var upstream = new PausedUpstream(SMALL).resume();
        final var entered = new CountDownLatch(1);
        try (var client = this.connect()) {
            client.get(this.handle(context -> {
                entered.countDown();
                await(() -> context.response().closed());
                final var resource = resource();
                responder.send(context, grant(resource), resource, upstream, Map.of());
            }));
            entered.await();
        }
        this.awaitHandled();
        assertEquals(0, upstream.fetches());
        this.assertLogged(0);
    }

    /** Clients leave while they wait for the first byte or for the next one, and none may keep anything. */
    @Test
    void stormOfLeavingClientsLeavesNothingBehind() throws Exception {
        final var cache = this.fills(this.index, 9, CLIENTS, CLIENTS, Long.MAX_VALUE);
        for (var round = 0; round < 2; round++) {
            this.storm(cache);
        }
        // Every place is free again: for a request that waits for its first byte, and for a reader.
        this.serveAllAtOnce(cache, new PausedUpstream(STORMED).silent());
        this.serveAllAtOnce(cache, new PausedUpstream(STORMED));
        this.assertLogged(0);
        OpenFiles.assertNoneIn(this.root);
    }

    /** A third leaves before the first byte, a third in the middle of the content, and the rest stays. */
    private void storm(final CacheFills cache) throws Exception {
        final var silent = new PausedUpstream(STORMED).silent();
        final var started = new PausedUpstream(STORMED);
        final var resource = resource();
        final var early = this.serve(cache, silent, Map.of());
        final var late = this.serve(cache, resource, started, new FillLog(), Map.of());
        final var stay = this.serve(cache, resource, started, new FillLog(), Map.of());
        final var port = this.url.getPort();
        try (var leavingEarly = new Crowd(port, CLIENTS / 3, early);
                var leavingLate = new Crowd(port, CLIENTS / 3, late);
                var staying = new Crowd(port, CLIENTS / 3, stay)) {
            final var handled = this.take(CLIENTS / 3 * 3);
            leavingEarly.leave();
            leavingLate.heads();
            leavingLate.leave();
            // Neither upstream moves, so only the disconnect can end these threads.
            for (final var handling : handled) {
                if (!handling.request().path().equals(stay)) {
                    handling.thread().join();
                }
            }
            silent.resume();
            started.resume();
            staying.assertComplete(STORMED);
            for (final var handling : handled) {
                handling.thread().join();
            }
        }
    }

    /** As many clients as the limits have places get the content, all of them waiting for the upstream together. */
    private void serveAllAtOnce(final CacheFills cache, final PausedUpstream upstream) throws Exception {
        try (var clients = new Crowd(this.url.getPort(), CLIENTS, this.serve(cache, upstream, Map.of()))) {
            final var handled = this.take(CLIENTS);
            for (final var handling : handled) {
                await(() -> handling.thread().getState() == Thread.State.WAITING || !handling.thread().isAlive());
            }
            upstream.resume();
            clients.assertComplete(STORMED);
            for (final var handling : handled) {
                handling.thread().join();
            }
        }
    }

    /** The oldest requests not awaited yet, once there are so many. */
    private List<Handling> take(final int count) throws InterruptedException {
        final var taken = new ArrayList<Handling>();
        while (taken.size() < count) {
            taken.add(this.handlings.take());
        }
        return taken;
    }

    /** What HEAD gets for a refusal: Vert.x declares no length there. */
    private static String headOf(final String refusal) {
        return refusal.replace("content-length: 0\r\n", "");
    }

    private static byte[] randomBytes(final int length) {
        final var bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        return bytes;
    }

    private static Resource resource() {
        return new Resource(new ResourceKey(UUID.randomUUID().toString(), "upstream", "path"), Optional.empty(),
                Verification.VERIFIED);
    }

    private static void await(final BooleanSupplier condition) {
        while (!condition.getAsBoolean()) {
            // Not a spin, which would keep the only carrier thread of a small machine from everyone else.
            LockSupport.parkNanos(1000);
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether the kernel refuses to take more bytes. Only the event loop can tell, between two attempts to write. */
    private static boolean takesNoMore(final Handling handling) {
        final var full = new CompletableFuture<Boolean>();
        handling.eventLoop().runOnContext(nothing -> full.complete(handling.request().response().writeQueueFull()));
        return full.join();
    }

    /**
     * Checks, once the server is done with every request and fill, that so many failures were logged, a line each, and
     * no more.
     */
    private void assertLogged(final int failures) throws InterruptedException {
        while (!this.handlings.isEmpty()) {
            this.awaitHandled();
        }
        for (final var fill : this.fillThreads) {
            fill.join();
        }
        assertEquals(failures, this.log.entries().size(), () -> this.log.entries().toString());
        assertTrue(this.log.entries().stream()
                .allMatch(entry -> entry
                        .startsWith(entry.contains("UntrustedContentException: ") || entry.contains("DeniedException: ")
                                ? "WARN Security event, no content: " : "WARN No content: ")
                        && entry.lines().count() == 1));
    }

    /** For the repository of the resource, which anyone may read. */
    private static Grant grant(final Resource resource) {
        return grant(resource, Repository.ANONYMOUS, List.of(), List.of());
    }

    private static Grant grant(final Resource resource, final String access, final List<AccessToken> tokens,
            final List<String> authorization) {
        final var repository = new Repository(resource.key().repository(), Format.MAVEN,
                URI.create("https://npm.example.org/"), Set.of(access), List.of(), Optional.empty(),
                new Freshness(Duration.ZERO, Duration.ZERO, false), Set.of(), Optional.empty());
        return (Grant) new AccessRules(tokens, InstantSource.system()).check(repository, authorization, "client");
    }

    /** For the repository of the resource, which needs a token. */
    private static Grant tokenGrant(final Resource resource) {
        final var token = "nucleus_" + "0".repeat(64);
        final var known =
                new AccessToken("ci", Digest.sha256Of(token.getBytes(StandardCharsets.US_ASCII)), LocalDate.MAX);
        final var login = Base64.getEncoder().encodeToString((":" + token).getBytes(StandardCharsets.US_ASCII));
        return grant(resource, "ci", List.of(known), List.of("Basic " + login));
    }

    private CacheFills fills(final CacheIndex cacheIndex, final int places, final int readers) throws IOException {
        return this.fills(cacheIndex, places, 9, readers, Long.MAX_VALUE);
    }

    private CacheFills fills(final CacheIndex cacheIndex, final int places, final int pending, final int readers,
            final long unwatched) throws IOException {
        return new CacheFills(
                BlobStore.open(this.root, cacheIndex, new StoreLimits(Long.MAX_VALUE, Map.of(), 0), NO_RULES),
                new FillLimits(places, places, places, places, pending, readers, Duration.ZERO, Duration.ofHours(1),
                        unwatched, Duration.ofHours(1)),
                new FillLog(), task -> this.fillThreads.add(Thread.startVirtualThread(task)));
    }

    /** Gets missing content, so that it is stored. */
    private void store(final WireClient client, final String path, final byte[] content) throws Exception {
        client.get(path);
        client.response().assertComplete(content);
        this.awaitHandled();
    }

    private WireClient connect() throws IOException {
        return new WireClient(this.url.getPort());
    }

    /** Lets something handle requests, and returns the path to request. */
    private String handle(final Consumer<RoutingContext> handler) {
        final var name = UUID.randomUUID().toString();
        this.endpoint.handle(name, context -> {
            this.handlings.add(new Handling(context.request(), Thread.currentThread(), Vertx.currentContext()));
            handler.accept(context);
        });
        return this.url.getPath() + name;
    }

    /** Reads a resource for requests whose results go to the queue; a request with content gets an empty response. */
    private String read(final CacheFills cache, final Resource resource, final ContentSource upstream,
            final Queue<Optional<byte[]>> results) {
        final var responder = new FillResponder(cache, new FillLog());
        return this.handle(context -> {
            final var result = responder.read(context, grant(resource), resource, upstream);
            results.add(result);
            if (result.isPresent()) {
                context.response().end();
            }
        });
    }

    /** Reads a resource as a stream, as {@link #read} does as bytes. */
    private <T> String readStream(final Resource resource, final ContentSource upstream,
            final FillResponder.ContentReading<T> reading, final Queue<Optional<T>> results) {
        final var responder = new FillResponder(this.fills, new FillLog());
        return this.handle(context -> {
            final var result = responder.read(context, grant(resource), resource, upstream, reading);
            results.add(result);
            if (result.isPresent()) {
                context.response().end();
            }
        });
    }

    /** Sends a resource only if it is stored; a request for one that is not gets "missed". */
    private String sendStored(final CacheFills cache, final Resource resource, final Queue<Boolean> answers,
            final Map<String, String> headers) {
        final var responder = new FillResponder(cache, new FillLog());
        return this.handle(context -> {
            final var answered = responder.sendStored(context, grant(resource), resource, headers);
            answers.add(answered);
            if (!answered) {
                context.response().end("missed");
            }
        });
    }

    /** Fetches content, so that it is stored. */
    private void storeNow(final Resource resource, final byte[] content) throws Exception {
        try (var client = this.connect()) {
            this.store(client,
                    this.serve(this.fills, resource, new PausedUpstream(content).resume(), new FillLog(), Map.of()),
                    content);
        }
    }

    private void deleteStored() throws IOException {
        try (var files = Files.walk(this.root.resolve("blobs"))) {
            Files.delete(files.filter(Files::isRegularFile).findFirst().orElseThrow());
        }
    }

    /** Serves a new resource on a response that already has every field that only {@code Answer} decides. */
    private String servePrepared(final CacheFills cache, final ContentSource upstream,
            final Map<String, String> headers) {
        final var responder = new FillResponder(cache, new FillLog());
        final var resource = resource();
        return this.handle(context -> {
            // Named here, so that a field missing from Answer.HEADERS is noticed.
            List.of("accept-ranges", "content-length", "content-range", "etag", "last-modified", "transfer-encoding")
                    .forEach(name -> context.response().putHeader(name, "9"));
            context.response().putHeader("cache-control", "public");
            responder.send(context, grant(resource), resource, upstream, headers);
        });
    }

    /** Serves a new resource for a caller that tries to replace the headers against active content, twice. */
    private String serveUnguarded(final ContentSource upstream) {
        final var responder = new FillResponder(this.fills, new FillLog());
        final var resource = resource();
        return this.handle(context -> {
            UNGUARDED.forEach(context.response()::putHeader);
            responder.send(context, grant(resource), resource, upstream, Map.of("X-CONTENT-TYPE-OPTIONS", "adapter",
                    "content-security-policy", "default-src *", "CONTENT-disposition", "inline"));
        });
    }

    private String serve(final CacheFills cache, final Resource resource, final ContentSource upstream,
            final FillListener listener, final Map<String, String> headers) {
        final var responder = new FillResponder(cache, listener);
        return this.handle(context -> responder.send(context, grant(resource), resource, upstream, headers));
    }

    /** Serves a new resource. */
    private String serve(final CacheFills cache, final ContentSource upstream) {
        return this.serve(cache, upstream, Map.of());
    }

    private String serve(final CacheFills cache, final ContentSource upstream, final Map<String, String> headers) {
        return this.serve(cache, resource(), upstream, new FillLog(), headers);
    }

    private String serve(final CacheFills cache, final Resource resource, final ContentSource upstream,
            final Dialect dialect) {
        final var responder = new FillResponder(cache, new FillLog());
        return this.handle(context -> responder.send(context, grant(resource), resource, upstream, dialect));
    }

    /** Names the digest, where there is one, and refuses without a text. */
    private static Dialect digestDialect() {
        return dialect(
                sha256 -> sha256.map(digest -> Map.of("Docker-Content-Digest", digest.toString())).orElse(Map.of()),
                status -> Optional.empty());
    }

    private static Dialect dialect(final Function<Optional<Digest>, Map<String, String>> headers,
            final Function<Status, Optional<String>> refusal) {
        return new Dialect() {
            @Override
            public Map<String, String> headers(final Optional<Digest> sha256) {
                return headers.apply(sha256);
            }

            @Override
            public Optional<String> refusal(final Status status) {
                return refusal.apply(status);
            }
        };
    }

    /** Waits until the server is done with the oldest request not awaited yet. */
    private void awaitHandled() throws InterruptedException {
        this.handlings.take().thread().join();
    }

    /**
     * Stores content and returns a path that serves it from a file which loses most of itself once the reader is open,
     * as the head of the response is about to go out: a file damaged before that would be fetched again.
     */
    private String serveDamaged(final FillListener listener) throws Exception {
        final var resource = resource();
        final var upstream = new PausedUpstream(LARGE).resume();
        try (var client = this.connect()) {
            this.store(client, this.serve(this.fills, resource, upstream, new FillLog(), Map.of()), LARGE);
        }
        final var responder = new FillResponder(this.fills, listener);
        return this.handle(context -> {
            context.addHeadersEndHandler(nothing -> this.truncateStored());
            responder.send(context, grant(resource), resource, upstream, Map.of());
        });
    }

    private void truncateStored() {
        try (var files = Files.walk(this.root.resolve("blobs"));
                var file = FileChannel.open(files.filter(Files::isRegularFile).findFirst().orElseThrow(),
                        StandardOpenOption.WRITE)) {
            file.truncate(100_000);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
