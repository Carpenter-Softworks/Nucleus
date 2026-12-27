package de.vptr.nucleus.core.nvd;

import static de.vptr.nucleus.core.parse.Gzips.gzip;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.requested;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.upstream.InterruptedRead;
import de.vptr.nucleus.core.upstream.RefusalListener;
import de.vptr.nucleus.core.upstream.TestUpstream;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NvdRepositoryTest {

    static final NvdFile FEED = new NvdFile("nvdcve-2.0-2024.json.gz");
    static final NvdFile META = FEED.meta();
    static final String FEED_PATH = "/" + FEED.path();
    static final String META_PATH = "/" + META.path();
    static final Instant DATE = Instant.parse("2026-12-25T08:02:30Z");
    static final byte[] JSON = "{\"vulnerabilities\":[]}".repeat(20).getBytes(UTF_8);
    static final Freshness FRESHNESS = new Freshness(Duration.ofHours(1), Duration.ZERO, false);
    private static final String TYPE = "application/x-gzip";
    private static final String NOT_A_META = ": not the .meta that was asked for";
    /** The most that a {@code .meta} may hold. */
    private static final int MAX_META = 64 * 1024;

    /** The {@code .meta} of a feed with this packed length and these unpacked bytes, as NVD writes it. */
    static String meta(final Instant date, final long gzSize, final byte[] unpacked) {
        final var hash = Digest.sha256Of(unpacked).hex().toUpperCase(Locale.ROOT);
        return "lastModifiedDate:" + date + "\r\nsize:" + unpacked.length + "\r\nzipSize:1\r\ngzSize:" + gzSize
                + "\r\nsha256:" + hash + "\r\n";
    }

    /** The packed feed of this content, one {@code char} per byte, as the server sends it. */
    static String packed(final byte[] unpacked) throws IOException {
        return new String(gzip(unpacked), ISO_8859_1);
    }

    /** A body without a declared length. */
    static String chunked(final String body) {
        return TestUpstream.response(200, Integer.toHexString(body.length()) + "\r\n" + body + "\r\n0\r\n\r\n",
                "Transfer-Encoding: chunked");
    }

    /** A repository whose mirrors are these paths of the server, {@code /} if none is named. */
    static NvdRepository repository(final TestUpstream server, final String... roots)
            throws GeneralSecurityException, IOException {
        return repository(server, 100_000, roots);
    }

    private static NvdRepository repository(final TestUpstream server, final long largestFile, final String... roots)
            throws GeneralSecurityException, IOException {
        return repository(server.mirrors(roots), largestFile, (host, cause) -> {
        });
    }

    private static NvdRepository repository(final List<Upstream> mirrors, final long largestFile,
            final RefusalListener listener) throws GeneralSecurityException, IOException {
        return new NvdRepository(
                new Repository("nvd", Format.NVD, URI.create("https://nucleus.example/nvd/"),
                        Set.of(Repository.ANONYMOUS), mirrors, Optional.empty(), FRESHNESS, Set.of()),
                largestFile, listener, Duration.ofMinutes(1));
    }

    /** What a stored {@code .meta} of this date says of the feed of {@link #JSON}. */
    static FeedMeta asked(final Instant date) {
        return asked(date, JSON);
    }

    /** As {@link #asked(Instant)}, of these unpacked bytes. The length plays no part in a fetch. */
    static FeedMeta asked(final Instant date, final byte[] unpacked) {
        return new FeedMeta(date, 1, Digest.sha256Of(unpacked));
    }

    private static List<String> paths(final TestUpstream server) {
        return server.requests().stream().map(TestUpstream::requested).toList();
    }

    private static byte[] body(final UpstreamResponse response) throws IOException {
        return response.body().readAllBytes();
    }

    private static <T extends IOException> T assertFails(final Class<T> type, final String message,
            final TestUpstream server, final Executable fetch) {
        final var failure = assertThrows(type, fetch);
        assertEquals("localhost:" + server.port() + message, failure.getMessage());
        return failure;
    }

    @Test
    void cachesMetaByNameAndFeedByNameAndDate() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var meta = repository.meta(META);
            assertEquals(meta, repository.meta(FEED));
            assertEquals("nvd", meta.key().repository());
            assertTrue(meta.key().upstream().startsWith("localhost:" + server.port() + "#"));
            assertEquals("nvdcve-2.0-2024.meta", meta.key().path());
            assertEquals(Optional.of(FRESHNESS), meta.freshness());
            assertEquals(Verification.UNVERIFIED, meta.minimum());

            final var feed = repository.feed(FEED, asked(DATE));
            assertEquals("nvd", feed.key().repository());
            assertEquals(meta.key().upstream(), feed.key().upstream());
            assertEquals(meta.key().upstream(), repository.upstream());
            assertEquals("nvdcve-2.0-2024.json.gz/2026-12-25T08:02:30Z", feed.key().path());
            assertEquals(Freshness.UNTIL_EVICTED, feed.freshness());
            assertEquals(Verification.UNVERIFIED, feed.minimum());
        }
    }

    @Test
    void refusesMetaWhereFeedIsMeant() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            assertEquals("Not a feed",
                    assertThrows(IllegalArgumentException.class, () -> repository.feed(META, asked(DATE)))
                            .getMessage());
            assertEquals("Not a feed",
                    assertThrows(IllegalArgumentException.class, () -> repository.feedSource(META, asked(DATE)))
                            .getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "nvdcve-2.0-2024.meta", "nvdcve-2.0-2024.json.gz" })
    void passesMetaOnAsItIs(final String path) throws Exception {
        final var meta = meta(DATE, 7, JSON) + "other:kept\n\n";
        try (var server = serving(Map.of(META_PATH, file(meta, "Content-Type: text/plain")));
                var repository = repository(server);
                var response = repository.metaSource(new NvdFile(path)).fetch()) {
            assertEquals(OptionalLong.of(meta.length()), response.length());
            assertEquals(Optional.of("text/plain"), response.contentType());
            assertEquals(Set.of(), response.advertised());
            assertArrayEquals(meta.getBytes(ISO_8859_1), body(response));
            assertEquals(List.of(META_PATH), paths(server));
            assertTrue(server.requests().getFirst().contains("Accept: */*\r\n"));
        }
    }

    @Test
    void refusesMetaThatDoesNotParse() throws Exception {
        try (var server = serving(Map.of(META_PATH, file("<html></html>"))); var repository = repository(server)) {
            assertFails(IOException.class, NOT_A_META, server, () -> repository.metaSource(META).fetch());
            assertFails(IOException.class, NOT_A_META, server, () -> repository.feedSource(FEED, asked(DATE)).fetch());
            assertEquals(List.of(META_PATH, META_PATH), paths(server));
        }
    }

    /** A first mirror that is unavailable makes the second one, a later one, answer. */
    @ParameterizedTest
    @CsvSource({ "404, false", "410, false", "404, true", "410, true" })
    void findsNothingWhereMirrorHasNoMeta(final int status, final boolean later, @TempDir final Path root)
            throws Exception {
        final var answers = later ? Map.of("/one" + META_PATH, status(503), "/two" + META_PATH, status(status))
                : Map.of("/one" + META_PATH, status(status));
        final var once = later ? List.of("/one" + META_PATH, "/two" + META_PATH) : List.of("/one" + META_PATH);
        final var fills = TestFills.open(root);
        try (var server = serving(answers); var repository = repository(server, "/one/", "/two/")) {
            for (final var file : List.of(Map.entry(repository.meta(META), repository.metaSource(META)),
                    Map.entry(repository.feed(FEED, asked(DATE)), repository.feedSource(FEED, asked(DATE))))) {
                server.requests().clear();
                final var failure =
                        assertFails(FillException.class, ": status " + status, server, file.getValue()::fetch);
                assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
                assertEquals(once, paths(server));

                // Only what the first mirror does not have is remembered, so that nobody is asked again.
                server.requests().clear();
                for (var i = 0; i < 2; i++) {
                    TestFills.refusal(fills, file.getKey(), file.getValue());
                }
                assertEquals(later ? Collections.nCopies(2, once).stream().flatMap(List::stream).toList() : once,
                        paths(server));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 404, 410 })
    void findsNothingWhereMirrorHasNoFeed(final int status) throws Exception {
        try (var server = serving(Map.of(META_PATH, file(meta(DATE, 7, JSON)), FEED_PATH, status(status)));
                var repository = repository(server)) {
            final var failure = assertFails(FillException.class, ": status " + status, server,
                    () -> repository.feedSource(FEED, asked(DATE)).fetch());
            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            assertEquals(List.of(META_PATH, FEED_PATH), paths(server));
        }
    }

    @Test
    void failsAtAnotherStatus() throws Exception {
        try (var server = serving(Map.of(META_PATH, status(403))); var repository = repository(server)) {
            assertFails(IOException.class, ": status 403", server, () -> repository.metaSource(META).fetch());
        }
    }

    @Test
    void fetchesMetaAndThenFeed() throws Exception {
        final var feed = packed(JSON);
        try (var server = serving(Map.of(META_PATH, file(meta(DATE, feed.length(), JSON)), FEED_PATH,
                file(feed, "Content-Type: " + TYPE)));
                var repository = repository(server);
                var response = repository.feedSource(FEED, asked(DATE)).fetch()) {
            assertEquals(OptionalLong.of(feed.length()), response.length());
            assertEquals(Optional.of(TYPE), response.contentType());
            assertEquals(Set.of(), response.advertised());
            assertArrayEquals(feed.getBytes(ISO_8859_1), body(response));
            assertEquals(List.of(META_PATH, FEED_PATH), paths(server));
        }
    }

    /** The first {@code .meta} is of an older feed, the second one is what the feed is checked against. */
    @Test
    void asksForBothAgainIfTheyDoNotBelongTogether() throws Exception {
        final var feed = packed(JSON);
        final var metas = new AtomicInteger();
        try (var server = TestUpstream.byHead((head, out) -> {
            if (META_PATH.equals(requested(head))) {
                TestUpstream.send(out, file(metas.getAndIncrement() == 0 ? meta(DATE, feed.length() + 1, new byte[0])
                        : meta(DATE, feed.length(), JSON)));
            } else {
                TestUpstream.send(out, file(feed));
            }
        });
                var repository = repository(server);
                // Both are newer than the stored one, so that their hashes are not compared with its own.
                var response = repository.feedSource(FEED, asked(DATE.minusSeconds(1))).fetch()) {
            assertArrayEquals(feed.getBytes(ISO_8859_1), body(response));
            assertEquals(List.of(META_PATH, FEED_PATH, META_PATH, FEED_PATH), paths(server));
        }
    }

    /** The feeds never end, so that the server only gets past them once their connections are gone. */
    @Test
    void failsIfTheyDoNotBelongTogetherTwice() throws Exception {
        final var gone = new CountDownLatch(2);
        try (var server = TestUpstream.byHead((head, out) -> {
            if (META_PATH.equals(requested(head))) {
                TestUpstream.send(out, file(meta(DATE, 7, JSON)));
                return;
            }
            try {
                TestUpstream.trickle(out, TestUpstream.response(200, "", "Content-Length: 1000"), "x",
                        Duration.ofMillis(50));
            } finally {
                gone.countDown();
            }
        }); var repository = repository(server)) {
            assertFails(IOException.class, ": a feed and a .meta that do not belong together", server,
                    () -> repository.feedSource(FEED, asked(DATE)).fetch());
            assertEquals(List.of(META_PATH, FEED_PATH, META_PATH, FEED_PATH), paths(server));
            assertTrue(gone.await(10, TimeUnit.SECONDS), "a feed's connection is still open");
        }
    }

    @Test
    void refusesMirrorWhoseMetaIsOlder() throws Exception {
        try (var server = serving(Map.of(META_PATH, file(meta(DATE.minusSeconds(1), 7, JSON))));
                var repository = repository(server)) {
            assertFails(IOException.class, ": a feed older than the .meta that is stored", server,
                    () -> repository.feedSource(FEED, asked(DATE)).fetch());
            assertEquals(List.of(META_PATH), paths(server));
        }
    }

    @Test
    void refusesMirrorWhoseMetaOfTheStoredDateNamesAnotherHash() throws Exception {
        try (var server = serving(Map.of(META_PATH, file(meta(DATE, 7, new byte[0]))));
                var repository = repository(server)) {
            assertFails(UntrustedContentException.class, ": a .meta of the stored date that names another hash", server,
                    () -> repository.feedSource(FEED, asked(DATE)).fetch());
            assertEquals(List.of(META_PATH), paths(server));
        }
    }

    @Test
    void takesNewerFeedAndChecksItAgainstTheMirrorsMeta() throws Exception {
        final var feed = packed(JSON);
        try (var server =
                serving(Map.of(META_PATH, file(meta(DATE.plusSeconds(1), feed.length(), JSON)), FEED_PATH, file(feed)));
                var repository = repository(server);
                var response = repository.feedSource(FEED, asked(DATE, new byte[0])).fetch()) {
            assertArrayEquals(feed.getBytes(ISO_8859_1), body(response));
        }
    }

    @Test
    void takesFeedWithoutDeclaredLength() throws Exception {
        final var feed = packed(JSON);
        try (var server = serving(Map.of(META_PATH, file(meta(DATE, feed.length(), JSON)), FEED_PATH, chunked(feed)));
                var repository = repository(server);
                var response = repository.feedSource(FEED, asked(DATE)).fetch()) {
            assertEquals(OptionalLong.empty(), response.length());
            assertArrayEquals(feed.getBytes(ISO_8859_1), body(response));
        }
    }

    @Test
    void failsAtTheEndOfFeedWithAnotherHash() throws Exception {
        final var feed = packed(JSON);
        try (var server =
                serving(Map.of(META_PATH, file(meta(DATE, feed.length(), new byte[0])), FEED_PATH, file(feed)));
                var repository = repository(server);
                var response = repository.feedSource(FEED, asked(DATE, new byte[0])).fetch()) {
            assertThrows(UntrustedContentException.class, () -> body(response));
        }
    }

    @Test
    void takesBothFromTheNextMirrorIfTheFirstIsUnavailable() throws Exception {
        final var feed = packed(JSON);
        try (var server = serving(Map.of("/one" + META_PATH, status(503), "/two" + META_PATH,
                file(meta(DATE, feed.length(), JSON)), "/two" + FEED_PATH, file(feed)));
                var repository = repository(server, "/one/", "/two/")) {
            try (var response = repository.feedSource(FEED, asked(DATE)).fetch()) {
                assertArrayEquals(feed.getBytes(ISO_8859_1), body(response));
            }
            try (var response = repository.metaSource(META).fetch()) {
                assertEquals(OptionalLong.of(meta(DATE, feed.length(), JSON).length()), response.length());
            }
            assertEquals(List.of("/one" + META_PATH, "/two" + META_PATH, "/two" + FEED_PATH, "/one" + META_PATH,
                    "/two" + META_PATH), paths(server));
        }
    }

    @Test
    void takesBothFromTheNextMirrorIfTheFirstFailsAtTheFeed() throws Exception {
        final var feed = packed(JSON);
        final var meta = file(meta(DATE, feed.length(), JSON));
        try (var server = serving(Map.of("/one" + META_PATH, meta, "/one" + FEED_PATH, status(503), "/two" + META_PATH,
                meta, "/two" + FEED_PATH, file(feed)));
                var repository = repository(server, "/one/", "/two/");
                var response = repository.feedSource(FEED, asked(DATE)).fetch()) {
            assertArrayEquals(feed.getBytes(ISO_8859_1), body(response));
            assertEquals(List.of("/one" + META_PATH, "/one" + FEED_PATH, "/two" + META_PATH, "/two" + FEED_PATH),
                    paths(server));
        }
    }

    /** The limit on feeds, which is larger here, is none for a {@code .meta}. */
    @Test
    void limitsMeta() throws Exception {
        final var start = meta(DATE, 7, JSON) + "other:";
        final var largest = start + "x".repeat(MAX_META - start.length());
        try (var server = serving(Map.of("/one" + META_PATH, file(largest), "/two" + META_PATH, file(largest + "x")));
                var allowed = repository(server, "/one/");
                var refusing = repository(server, "/two/")) {
            try (var response = allowed.metaSource(META).fetch()) {
                assertEquals(OptionalLong.of(MAX_META), response.length());
            }
            for (final var source : List.of(refusing.metaSource(META), refusing.feedSource(FEED, asked(DATE)))) {
                assertFails(IOException.class, ": a body larger than allowed", server, source::fetch);
            }
        }
    }

    /** Random bytes do not pack, so that the feed is larger than what a {@code .meta} may be. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void limitsFeedByTheLargestFile(final boolean tooLarge) throws Exception {
        final var unpacked = new byte[2 * MAX_META];
        new Random(1).nextBytes(unpacked);
        final var feed = packed(unpacked);
        try (var server = serving(Map.of(META_PATH, file(meta(DATE, feed.length(), unpacked)), FEED_PATH, file(feed)));
                var repository = repository(server, tooLarge ? feed.length() - 1 : feed.length())) {
            final var source = repository.feedSource(FEED, asked(DATE, unpacked));
            if (tooLarge) {
                assertFails(IOException.class, ": a body larger than allowed", server, source::fetch);
                return;
            }
            try (var response = source.fetch()) {
                assertArrayEquals(feed.getBytes(ISO_8859_1), body(response));
            }
        }
    }

    /**
     * The adapter reads a {@code .meta} whole inside the fetch of its feed, and the feed is read through a body that
     * unpacks it. An interrupt has to end either as itself, since a broken body would let a stale copy stand in.
     */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void interruptWhileReadingEndsTheRequest(final boolean meta) throws Exception {
        final var feed = packed(JSON);
        try (var server = TestUpstream.byHead((head, out) -> {
            final var asksForMeta = META_PATH.equals(requested(head));
            final var content = asksForMeta ? meta(DATE, feed.length(), JSON) : feed;
            // Half of the file whose reading is interrupted, and no more. The server goes on to read from the
            // connection, and so sees the client close it.
            TestUpstream.send(out, meta == asksForMeta ? TestUpstream.response(200,
                    content.substring(0, content.length() / 2), "Content-Length: " + content.length()) : file(content));
        }); var repository = repository(server)) {
            final var fetched = new CountDownLatch(1);
            final var read = new InterruptedRead(() -> {
                try (var response = repository.feedSource(FEED, asked(DATE)).fetch()) {
                    fetched.countDown();
                    body(response);
                }
            });

            if (meta) {
                read.awaitFrame(frame -> "readAllBytes".equals(frame.getMethodName()));
            } else {
                assertTrue(fetched.await(10, TimeUnit.SECONDS));
            }
            read.interrupt();

            // The fetch never got past the .meta.
            assertEquals(meta ? 1 : 0, fetched.getCount());
            assertTimeoutPreemptively(Duration.ofSeconds(5), server::awaitClosed);
            assertEquals(meta ? List.of(META_PATH) : List.of(META_PATH, FEED_PATH), paths(server));
        }
    }

    @Test
    void asksNothingOnceClosed() throws Exception {
        try (var server = serving(Map.of(META_PATH, file(meta(DATE, 7, JSON))))) {
            final var repository = repository(server);
            repository.close();

            assertThrows(IOException.class, () -> repository.metaSource(META).fetch());

            assertEquals(List.of(), server.requests());
        }
    }

    @Test
    void reportsRefusedAddressToTheListener() throws Exception {
        final var refused = new CopyOnWriteArrayList<String>();
        try (var server = serving(Map.of())) {
            // An upstream that allows no private address, so none on the loopback address either.
            final var mirror = TestUpstream.loggingIn(server.url("localhost", "/").toString(), "user", "made-up");
            try (var repository = repository(List.of(mirror), 1000,
                    (host, cause) -> refused.add(host + " " + cause.getClass().getSimpleName()))) {
                assertThrows(IOException.class, () -> repository.feedSource(FEED, asked(DATE)).fetch());
            }

            assertEquals(List.of("localhost:" + server.port() + " " + "RefusedAddressException"), refused);
        }
    }
}
