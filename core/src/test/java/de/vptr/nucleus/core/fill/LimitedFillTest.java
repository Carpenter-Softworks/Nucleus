package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Downloads;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StoreFullException;
import de.vptr.nucleus.core.store.StoreLimits;

/** What the {@link FillLimits} do to requests and fills. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LimitedFillTest {

    private static final byte[] CONTENT = Contents.ofLength(2 * HOLD_BACK + 1000);
    private static final FedUpstream.Step ONE_BYTE = (buffer, offset) -> 1;

    @TempDir
    private Path root;

    private static void assertBusy(final TestCache cache, final String path, final ContentSource source) {
        assertEquals(Reason.BUSY, assertThrows(FillException.class,
                () -> cache.fills().request(TestCache.resource(path), "client", source).open()).reason());
    }

    /** The store has room for one of the two, so taking room for the other would evict the first. */
    @Test
    void descriptionOfContentThatIsNeverFetchedTakesNoRoom() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE),
                new StoreLimits(CONTENT.length + 1, Map.of(), 0));
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        cache.awaitFillsOver();
        final var other = TestCache.resource("other");
        assertEquals(CONTENT.length,
                cache.fills().request(other, "client", new FedUpstream(CONTENT)).describe().length());
        cache.awaitFillsOver();
        assertEquals(1, cache.filesIn("blobs").size(), "the stored content stays");
        cache.assertNothingLeft();
    }

    /** A running download has all the room but what the stored content takes, so nothing can be made for more. */
    @Test
    void fullStoreIsBusyAndLeavesHitsAlone() throws Exception {
        final var small = Contents.ofLength(1000);
        final var more = Contents.ofLength(1001);
        final var cache = new TestCache(this.root, TestCache.limits(2, 9, 9, Long.MAX_VALUE),
                new StoreLimits(CONTENT.length + small.length, Map.of(), 0));
        final var stored = TestCache.resource("stored");
        cache.fills().request(stored, "client", Contents.sending(small, small)).open().close();
        final var held = new FedUpstream(CONTENT);
        final var running = cache.request(held);
        held.send(CONTENT);
        assertBusy(cache, "other", Contents.sending(more, more));
        assertArrayEquals(small, new Request(cache.fills().request(stored, "client", held)::open).body());
        held.end();
        assertArrayEquals(CONTENT, running.body());
        cache.awaitFillsOver();
        assertEquals(1, cache.failures().size());
        final var refusal = assertInstanceOf(FillException.class, cache.failures().getFirst());
        assertEquals(Reason.BUSY, refusal.reason());
        assertInstanceOf(StoreFullException.class, refusal.getCause());
        assertArrayEquals(more, new Request(
                cache.fills().request(TestCache.resource("other"), "client", Contents.sending(more, more))::open)
                .body(), "there is room once the download is over");
        cache.assertNothingLeft();
    }

    /** A description is refused as the content would be, alone or in the fill of a request for that. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void descriptionOfRefusedContentGetsTheRefusal(final boolean joining) throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(2, 9, 9, Long.MAX_VALUE),
                new StoreLimits(CONTENT.length + 1, Map.of(), 0));
        final var held = new FedUpstream(CONTENT);
        final var running = cache.request(held);
        held.send(CONTENT);
        final var asked = new Checkpoint();
        final ContentSource refused = () -> {
            if (joining) {
                asked.run();
            }
            return Contents.sending(CONTENT, CONTENT).fetch();
        };
        final var other = TestCache.resource("other");
        final var reading = joining ? Optional.of(new Request(cache.fills().request(other, "client", refused)::open))
                : Optional.<Request>empty();
        if (joining) {
            asked.awaitArrival();
        }
        final var description = cache.describing(other, refused);
        if (joining) {
            cache.awaitParked(3);
            asked.open();
        }
        final var failure = assertThrows(ExecutionException.class, description::get).getCause();
        assertEquals(Reason.BUSY, assertInstanceOf(FillException.class, failure).reason());
        if (reading.isPresent()) {
            assertEquals(Reason.BUSY, reading.get().failure(FillException.class).reason());
        }
        held.end();
        assertArrayEquals(CONTENT, running.body());
        cache.assertNothingLeft();
    }

    @Test
    void contentLargerThanTheStoreFails() throws Exception {
        final var small = Contents.ofLength(1000);
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE),
                new StoreLimits(CONTENT.length - 1, Map.of(), 0));
        cache.fills().request(TestCache.resource("stored"), "client", Contents.sending(small, small)).open().close();
        final var failure = cache.request(Contents.sending(CONTENT, CONTENT)).fillFailure(IOException.class);
        assertEquals(RefusedContentException.class, failure.getClass());
        cache.awaitFillsOver();
        assertEquals(1, cache.filesIn("blobs").size(), "nothing went for it");
        assertEquals(1, cache.failures().size());
        cache.assertNothingLeft();
    }

    /**
     * There is room for all of the content but its last byte, in the whole store or beside a running download. Nothing
     * of content without a declared length is released before it is published, so its clients have none of it.
     */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void contentWithoutLengthThatOutgrowsTheStoreGivesNobodyOneByte(final boolean besideAnother) throws Exception {
        final var room = CONTENT.length - 1;
        final var cache = new TestCache(this.root, TestCache.limits(2, 9, 9, Long.MAX_VALUE),
                new StoreLimits(besideAnother ? room + CONTENT.length : room, Map.of(), 0));
        final var held = new FedUpstream(CONTENT);
        final var running = besideAnother
                ? Optional.of(new Request(cache.fills().request(TestCache.resource("running"), "client", held)::open))
                : Optional.<Request>empty();
        if (besideAnother) {
            held.send(CONTENT);
        }
        final var upstream = new FedUpstream(OptionalLong.empty());
        final var clients = List.of(cache.request(upstream), cache.request(upstream));
        upstream.send(CONTENT, 0, room);
        cache.awaitParked(besideAnother ? 3 : 2);
        upstream.feed(ONE_BYTE);
        for (final var client : clients) {
            assertEquals(besideAnother ? Reason.BUSY : Reason.FAILED, client.failure(FillException.class).reason());
            assertEquals(0, client.received().length);
        }
        if (running.isPresent()) {
            held.end();
            assertArrayEquals(CONTENT, running.get().body());
        }
        cache.awaitFillsOver();
        assertEquals(1, cache.failures().size());
        cache.assertNothingLeft();
    }

    @Test
    void pendingRequestsAreLimitedButStoredContentIsNot() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(2, 1, 9, Long.MAX_VALUE));
        final var small = new byte[1];
        cache.fills().request(TestCache.resource("stored"), "client", Contents.sending(small, small)).open().close();
        final var upstream = new FedUpstream(CONTENT);
        final var pending = cache.request(upstream);
        TestCache.await(() -> cache.fills().pendingRequests() == 1);
        assertBusy(cache, "other", upstream);
        assertBusy(cache, "a/b.jar", upstream);
        cache.fills().request(TestCache.resource("stored"), "client", upstream).open().close();
        upstream.send(CONTENT);
        cache.awaitParked(1);
        cache.open(upstream).close();
        upstream.end();
        assertArrayEquals(CONTENT, pending.body());
        cache.assertNothingLeft();
    }

    @Test
    void everyReaderReturnsItsPermit() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 1, 200, Long.MAX_VALUE));
        final var upstream = new FedUpstream(CONTENT);
        final var readers = new ArrayList<BlobReader>();
        readers.add(cache.open(upstream, () -> upstream.send(CONTENT)));
        for (final var stored : List.of(false, true)) {
            while (readers.size() < 200) {
                readers.add(cache.open(upstream));
            }
            assertEquals(200, cache.fills().openReaders());
            assertBusy(cache, "a/b.jar", upstream);
            assertEquals(0, cache.fills().pendingRequests());
            for (final var reader : readers) {
                reader.close();
                reader.close();
            }
            assertEquals(0, cache.fills().openReaders());
            readers.clear();
            if (!stored) {
                upstream.end();
                cache.awaitFillsOver();
            }
        }
        cache.assertNothingLeft();
    }

    @Test
    void fillWithoutPlaceIsBusy() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
        final var upstream = new FedUpstream(CONTENT);
        final var running = cache.request(upstream);
        upstream.send(CONTENT);
        assertBusy(cache, "other", upstream);
        cache.fills().request(TestCache.JAR, "another client", upstream).open().close();
        upstream.end();
        assertArrayEquals(CONTENT, running.body());
        cache.assertNothingLeft();
        assertEquals(Reason.BUSY, assertInstanceOf(FillException.class, cache.failures().getFirst()).reason());
        assertEquals(1, cache.failures().size());
        assertEquals(1, upstream.fetches());
    }

    /** Three places for fills, and one for each client or for each upstream. */
    @ParameterizedTest
    @CsvSource({ "1, 3, other client, https://upstream.example", "3, 1, client, https://other.example" })
    void fillTakesThePlaceOfItsClientAndUpstream(final int perClient, final int perUpstream, final String client,
            final String upstream) throws Exception {
        final var cache = new TestCache(this.root, TestCache.queueing(3, perClient, perUpstream));
        final var held = new FedUpstream(CONTENT);
        final var first = cache.request(held);
        held.send(CONTENT);
        cache.awaitParked(1);
        final var queued = new Request(cache.fills().request(TestCache.resource("queued"), "client",
                Contents.sending(CONTENT, CONTENT))::open);
        cache.awaitParked(2);
        cache.awaitQueued();
        final var free =
                new Resource(new ResourceKey("releases", upstream, "free"), Optional.empty(), Verification.UNVERIFIED);
        assertArrayEquals(CONTENT,
                new Request(cache.fills().request(free, client, Contents.sending(CONTENT, CONTENT))::open).body());
        held.end();
        assertArrayEquals(CONTENT, first.body());
        assertArrayEquals(CONTENT, queued.body());
        cache.assertNothingLeft();
    }

    /** Requests join and leave again, refused a place to read, and the bytes nobody waited for go on adding up. */
    @Test
    void refusedReaderDoesNotStartTheCountAnew() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 1, 1000));
        final var small = new byte[1];
        cache.fills().request(TestCache.resource("stored"), "client", Contents.sending(small, small)).open().close();
        final var held =
                cache.fills().request(TestCache.resource("stored"), "client", Contents.sending(small, small)).open();
        final var upstream = new FedUpstream(CONTENT);
        final var request = cache.fills().request(TestCache.JAR, "client", upstream);
        final var opening = new Request(request::open);
        cache.awaitParked(1);
        request.close();
        opening.failure(AsynchronousCloseException.class);
        upstream.send(CONTENT, 0, 600);
        assertBusy(cache, "a/b.jar", upstream);
        upstream.send(CONTENT, 600, 1000);
        assertBusy(cache, "a/b.jar", upstream);
        upstream.feed(ONE_BYTE);
        held.close();
        cache.assertNothingLeft();
        assertEquals(List.of("Given up after 1001 bytes that nobody waited for"),
                cache.failures().stream().map(Throwable::getMessage).toList());
    }

    @Test
    void fillIsGivenUpBeyondItsBytesWithoutReader() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, 1000));
        final var upstream = new FedUpstream(CONTENT);
        cache.open(upstream, () -> upstream.send(CONTENT, 0, 5000)).close();
        upstream.send(CONTENT, 5000, 6000);
        cache.open(upstream).close();
        upstream.send(CONTENT, 6000, 7000);
        assertEquals(1, cache.fills().joinableFills());
        assertEquals(1, upstream.fetches());
        upstream.feed(ONE_BYTE);
        cache.assertNothingLeft();
        assertEquals(List.of("Given up after 1001 bytes that nobody waited for"),
                cache.failures().stream().map(Throwable::getMessage).toList());
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
    }

    /** A request inside {@code open} counts as interested, however long the content without a length takes. */
    @Test
    void pendingRequestKeepsTheFillGoing() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, 0));
        final var upstream = new FedUpstream(OptionalLong.empty());
        final var pending = cache.request(upstream);
        upstream.send(CONTENT);
        upstream.end();
        assertArrayEquals(CONTENT, pending.body());
        cache.assertNothingLeft();
    }

    @Test
    void requestWithoutReaderPermitDoesNotKeepTheFillGoing() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 1, 0));
        final var upstream = new FedUpstream(CONTENT);
        final var reader = cache.open(upstream, () -> upstream.send(CONTENT, 0, 1));
        assertBusy(cache, "a/b.jar", upstream);
        assertEquals(0, cache.fills().pendingRequests());
        assertEquals(1, cache.fills().openReaders());
        upstream.send(CONTENT, 1, 2);
        reader.close();
        upstream.feed(ONE_BYTE);
        cache.assertNothingLeft();
        assertEquals(1, cache.failures().size());
    }

    /** The old fill is still closing its response when the new one starts, and must leave that one joinable. */
    @Test
    void requestAfterTheFillWasGivenUpStartsNewOne() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(2, 9, 9, 0));
        final var old = new FedUpstream(CONTENT);
        final var closing = new Checkpoint();
        old.onClose(closing);
        cache.open(old, () -> old.send(CONTENT, 0, 1)).close();
        old.feed(ONE_BYTE);
        closing.awaitArrival();
        final var fresh = new FedUpstream(CONTENT);
        final var first = cache.request(fresh);
        fresh.send(CONTENT);
        closing.open();
        TestCache.await(() -> cache.failures().size() == 1);
        final var second = cache.request(fresh);
        cache.awaitParked(2);
        fresh.end();
        assertArrayEquals(CONTENT, first.body());
        assertArrayEquals(CONTENT, second.body());
        assertEquals(1, fresh.fetches());
        cache.assertNothingLeft();
    }

    @Test
    void fillEndsBeyondItsDuration() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
        final var upstream = new FedUpstream(CONTENT);
        final var request = cache.request(upstream);
        upstream.send(CONTENT, 0, 1);
        cache.passTime(Duration.ofHours(1));
        upstream.send(CONTENT, 1, 2);
        cache.passTime(Duration.ofNanos(1));
        upstream.feed(ONE_BYTE);
        assertEquals("The fill took longer than PT1H", request.fillFailure(IOException.class).getMessage());
        cache.assertNothingLeft();
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
    }

    /** The content that arrives too late would be enough to begin a response. */
    @Test
    void overdueFillGivesNoReader() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
        final var upstream = new FedUpstream(CONTENT);
        final var opening = new FutureTask<>(() -> cache.open(upstream));
        Thread.ofVirtual().start(opening);
        cache.awaitParked(1);
        TestCache.await(() -> upstream.fetches() == 1);
        final var checking = new Checkpoint();
        cache.beforeClockRead(checking::run);
        cache.passTime(Duration.ofHours(1).plusNanos(1));
        upstream.feedAhead(FedUpstream.part(CONTENT, 0, HOLD_BACK));
        checking.awaitArrival();
        // Woken once, as the content began to arrive, the request parks again: none of it is released.
        cache.awaitParked(1);
        checking.open();
        final var failure =
                assertInstanceOf(FillException.class, assertThrows(ExecutionException.class, opening::get).getCause());
        assertEquals("The fill took longer than PT1H", Objects.requireNonNull(failure.getCause()).getMessage());
        cache.assertNothingLeft();
    }

    /** With the real clock, a limit of no time at all ends a fill, and the default limit does not. */
    @Test
    void durationIsMeasuredInRealTime() throws Exception {
        final var store = BlobStore.open(this.root, new InMemoryCacheIndex(), TestCache.ROOMY, TestCache.NO_RULES);
        final var upstream = Contents.sending(CONTENT, CONTENT);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var none =
                    new FillLimits(1, 1, 1, 1, 1, 1, Duration.ZERO, Duration.ZERO, Long.MAX_VALUE, Duration.ZERO);
            final var hasty = new CacheFills(store, none, (key, cause) -> {
            }, executor);
            assertEquals("The fill took longer than PT0S",
                    new Request(() -> hasty.request(TestCache.JAR, "client", upstream).open())
                            .fillFailure(IOException.class).getMessage());
            final var patient = new CacheFills(store, FillLimits.of(Downloads.DEFAULTS), (key, cause) -> {
            }, executor);
            assertArrayEquals(CONTENT,
                    new Request(() -> patient.request(TestCache.JAR, "client", upstream).open()).body());
        }
    }
}
