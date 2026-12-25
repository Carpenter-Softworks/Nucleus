package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.StoreLimits;
import de.vptr.nucleus.core.upstream.BrokenBodyException;

/**
 * Requests that come and go at the moment a fill changes. The tests that fix the order prove one interleaving each; the
 * others run into whichever comes and check what must hold in all of them.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FillRaceTest {

    private static final int ROUNDS = 200;
    private static final long SEED = 7;
    /** Of 400 requests under eviction: far fewer than are served, far more than by a store that refuses most. */
    private static final int MIN_SERVED = 200;
    /** The store's limit where content has to go. */
    private static final int QUOTA = 256 * 1024;
    private static final byte[] CONTENT = Contents.ofLength(HOLD_BACK + 1000);
    private static final byte[] CORRUPTED = Contents.corrupted(CONTENT);
    private static final ContentSource UNUSED = () -> {
        throw new IOException("There must be no second fetch");
    };

    @TempDir
    private Path root;

    private static void meet(final CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Leaves the content after its first byte for the fill, which meets the others before it gets the second. */
    private static void feedRest(final FedUpstream upstream, final CyclicBarrier barrier) {
        upstream.feedAhead((buffer, offset) -> {
            meet(barrier);
            return FedUpstream.part(CONTENT, 1, 2).read(buffer, offset);
        });
        upstream.feedAhead(FedUpstream.part(CONTENT, 2, HOLD_BACK));
        upstream.feedAhead(FedUpstream.part(CONTENT, HOLD_BACK, CONTENT.length));
        upstream.feedAhead((buffer, offset) -> -1);
    }

    /** A request that has looked into the index and looks for a fill only once the test lets it. */
    private record Late(TestCache cache, Resource resource, Checkpoint searched, Request request) {
    }

    /** Over a cache with nothing stored, or with a stale copy of the resource. */
    private Late late(final boolean stale) throws Exception {
        final var cache = new TestCache(this.root);
        if (stale) {
            Stored.store(cache, Stored.INDEX, Stored.STALE);
        }
        final var resource = stale ? Stored.INDEX : TestCache.JAR;
        final var searched = new Checkpoint();
        cache.index().afterNextFind(searched);
        final var request = cache.request(resource, UNUSED);
        searched.awaitArrival();
        return new Late(cache, resource, searched, request);
    }

    /**
     * The request looks into the index before the content is published, and for a fill after that. It finds nothing, or
     * a stale copy.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void lateRequestDoesNotFetchAgain(final boolean stale) throws Exception {
        final var late = this.late(stale);
        final var cache = late.cache();
        assertArrayEquals(CONTENT, cache.request(late.resource(), Contents.sending(CONTENT, CONTENT)).body());
        cache.awaitFillsOver();
        late.searched().open();
        assertArrayEquals(CONTENT, late.request().body());
        cache.assertNothingLeft();
    }

    /** The same, except that the fill is still there: the content is published and its readers do not know yet. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void requestJoiningPublishedFillGetsItsContent(final boolean stale) throws Exception {
        final var late = this.late(stale);
        final var cache = late.cache();
        final var published = new Checkpoint();
        cache.index().afterPublish(published);
        final var early = cache.request(late.resource(), Contents.sending(CONTENT, CONTENT));
        published.awaitArrival();
        late.searched().open();
        cache.awaitParked(2);
        published.open();
        assertArrayEquals(CONTENT, early.body());
        assertArrayEquals(CONTENT, late.request().body());
        cache.assertNothingLeft();
    }

    /** The request found the copy before it was removed, and looks for a fill after that. */
    @Test
    void lateRequestDoesNotGetTheRemovedCopy() throws Exception {
        final var late = this.late(true);
        final var cache = late.cache();
        cache.request(Stored.INDEX, Stored.GONE).failure(FillException.class);
        cache.awaitFillsOver();
        late.searched().open();
        assertEquals(Reason.NOT_FOUND, late.request().failure(FillException.class).reason());
        assertEquals(0, late.request().received().length);
        cache.assertNothingLeft();
    }

    /**
     * Requests that wait no time for a refresh meet its end. They get the copy or the new content, all of one of them,
     * whether the refresh succeeds or not.
     */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void requestMeetsTheEndOfTheRefresh(final boolean broken) throws Exception {
        final var cache = new TestCache(this.root,
                new FillLimits(2, 2, 2, 2, 2, Duration.ZERO, Duration.ofHours(1), Long.MAX_VALUE, Duration.ZERO));
        for (var round = 0; round < ROUNDS; round++) {
            Stored.store(cache, Stored.INDEX, Stored.STALE);
            final var barrier = new CyclicBarrier(2);
            final var upstream = new FedUpstream(CONTENT);
            final var early = cache.request(Stored.INDEX, upstream);
            // Both wait no time, so the first can have the copy before the fill has asked.
            TestCache.await(() -> upstream.fetches() == 1);
            upstream.send(CONTENT);
            // Before the refresh can end, or a slow start could give it the new content.
            assertArrayEquals(Stored.OLD, early.body());
            upstream.feed((buffer, offset) -> {
                meet(barrier);
                if (broken) {
                    throw new BrokenBodyException("broke off");
                }
                return -1;
            });
            final var late = new Request(() -> {
                meet(barrier);
                // It joins the refresh, or finds its content, or starts another one.
                return cache.open(Stored.INDEX, Contents.sending(CONTENT, CONTENT));
            });
            final var received = late.body();
            assertArrayEquals(received.length == CONTENT.length ? CONTENT : Stored.OLD, received);
            cache.assertNothingLeft();
            cache.index().evict(Stored.INDEX.key());
        }
    }

    /** The request joins the fill, finds its content stored, or comes after its failure and starts another. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void requestMeetsTheEndOfTheFill(final boolean corrupt) throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(2, 2, 2, 0));
        for (var round = 0; round < ROUNDS; round++) {
            final var barrier = new CyclicBarrier(2);
            final var upstream = new FedUpstream(CONTENT);
            final var early = cache.request(upstream);
            upstream.send(corrupt ? CORRUPTED : CONTENT);
            upstream.feed((buffer, offset) -> {
                meet(barrier);
                return -1;
            });
            final var late = new Request(() -> {
                meet(barrier);
                return cache.open(corrupt ? Contents.sending(CONTENT, CONTENT) : UNUSED);
            });
            if (corrupt) {
                early.fillFailure(UntrustedContentException.class);
                assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body(),
                        "whoever comes after the failure does not get it");
            } else {
                assertArrayEquals(CONTENT, early.body());
            }
            if (corrupt && !late.succeeded()) {
                late.fillFailure(UntrustedContentException.class);
            } else {
                assertArrayEquals(CONTENT, late.body());
            }
            cache.assertNothingLeft();
            cache.index().evict(TestCache.JAR.key());
        }
    }

    /** The request for the content joins the description's fill, or comes after it ended and starts another. */
    @Test
    void requestMeetsTheFillOfDescriptionAsItEndsAtTheHead() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(2, 2, 2, 0));
        for (var round = 0; round < ROUNDS; round++) {
            final var barrier = new CyclicBarrier(2);
            final var fetches = new AtomicInteger();
            final ContentSource upstream = () -> {
                if (fetches.incrementAndGet() == 1) {
                    meet(barrier);
                }
                return Contents.sending(CONTENT, CONTENT).fetch();
            };
            final var description =
                    new FutureTask<>(cache.fills().request(TestCache.JAR, "client", upstream)::describe);
            Thread.ofVirtual().start(description);
            final var reading = new Request(() -> {
                meet(barrier);
                return cache.open(upstream);
            });
            assertArrayEquals(CONTENT, reading.body());
            assertEquals(CONTENT.length, description.get().length());
            cache.assertNothingLeft();
            assertTrue(fetches.get() <= 2, () -> fetches + " fetches");
            cache.index().evict(TestCache.JAR.key());
        }
        assertEquals(List.of(), cache.failures());
    }

    /**
     * The fill of a description, of content without a declared length, is given up if the client leaves before the
     * chunk is counted and the request for the content has not joined yet. That one must not notice either way.
     */
    @Test
    void requestMeetsTheFillOfDescriptionAsItsClientLeaves() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(2, 2, 2, 0));
        for (var round = 0; round < ROUNDS; round++) {
            final var barrier = new CyclicBarrier(3);
            final var upstream = new FedUpstream(OptionalLong.empty(), Contents.sha256(CONTENT));
            final var describer = cache.fills().request(TestCache.JAR, "client", upstream);
            final var description = new FutureTask<>(describer::describe);
            Thread.ofVirtual().start(description);
            upstream.send(CONTENT, 0, 1);
            cache.awaitParked(1);
            feedRest(upstream, barrier);
            final var reading = new Request(() -> {
                meet(barrier);
                return cache.open(Contents.sending(CONTENT, CONTENT));
            });
            meet(barrier);
            describer.close();
            assertArrayEquals(CONTENT, reading.body());
            // The fill that the request for the content joined can be over before the client leaves.
            assertDescribedOrCalledOff(description);
            cache.assertNothingLeft();
            cache.index().evict(TestCache.JAR.key());
        }
        assertEquals(List.of(), cache.failures());
    }

    /**
     * The fill is given up if the reader leaves before the chunk is counted, and the newcomer has not joined yet. The
     * newcomer must not notice either way.
     */
    @Test
    void newcomerMeetsTheLastReaderLeavingAsTheFillPassesItsLimit() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(2, 2, 2, 0));
        for (var round = 0; round < ROUNDS; round++) {
            final var barrier = new CyclicBarrier(3);
            final var upstream = new FedUpstream(CONTENT);
            final var reader = cache.open(upstream, () -> upstream.send(CONTENT, 0, 1));
            feedRest(upstream, barrier);
            final var newcomer = new Request(() -> {
                meet(barrier);
                return cache.open(Contents.sending(CONTENT, CONTENT));
            });
            meet(barrier);
            reader.close();
            assertArrayEquals(CONTENT, newcomer.body());
            cache.assertNothingLeft();
            cache.index().evict(TestCache.JAR.key());
        }
        assertTrue(cache.failures().stream().allMatch(failure -> failure.toString().contains("Given up")));
    }

    /**
     * Requests for two resources and one place for fills, each called off at a moment of its own: before its fill is
     * started, while that waits for the place or runs, or after it ended. Some want the description only.
     */
    @Test
    void requestsCalledOffAtAnyMomentStrandNobody() throws Exception {
        final var cache = new TestCache(this.root, TestCache.queueing(1, 9, 9));
        final var random = new Random(0);
        final var resources = new Resource[] { TestCache.JAR, TestCache.resource("other") };
        for (var round = 0; round < ROUNDS; round++) {
            final var calledOff = new ArrayList<Request>();
            final var descriptions = new ArrayList<FutureTask<Description>>();
            for (var victim = 0; victim < 4; victim++) {
                final var request =
                        cache.fills().request(resources[victim % 2], "client", Contents.sending(CONTENT, CONTENT));
                final var delay = random.nextInt(500_000);
                if (random.nextBoolean()) {
                    final var description = new FutureTask<>(request::describe);
                    Thread.ofVirtual().start(description);
                    descriptions.add(description);
                } else {
                    calledOff.add(new Request(request::open));
                }
                Thread.ofVirtual().start(() -> {
                    LockSupport.parkNanos(delay);
                    request.close();
                });
            }
            LockSupport.parkNanos(random.nextInt(500_000));
            for (final var resource : resources) {
                assertArrayEquals(CONTENT,
                        new Request(cache.fills().request(resource, "client", Contents.sending(CONTENT, CONTENT))::open)
                                .body());
            }
            assertServedOrCalledOff(calledOff, descriptions);
            cache.assertNothingLeft();
            for (final var resource : resources) {
                cache.index().evict(resource.key());
            }
        }
    }

    private static void assertServedOrCalledOff(final List<Request> reading,
            final List<FutureTask<Description>> describing) throws Exception {
        for (final var request : reading) {
            if (request.succeeded()) {
                assertArrayEquals(CONTENT, request.body());
            } else {
                request.failure(AsynchronousCloseException.class);
            }
        }
        for (final var description : describing) {
            assertDescribedOrCalledOff(description);
        }
    }

    private static void assertDescribedOrCalledOff(final FutureTask<Description> description)
            throws InterruptedException {
        try {
            assertEquals(CONTENT.length, description.get().length());
        } catch (final ExecutionException e) {
            assertInstanceOf(AsynchronousCloseException.class, e.getCause());
        }
    }

    /**
     * Clients come, read, stall and leave while every other fetch is corrupt and content is evicted. Whoever reaches
     * the end has the right content, and nobody whose fill failed has any of the last 64 KiB.
     */
    @Test
    void nobodyEverCompletesRefusedContent() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(2, 6, 6, 0));
        final var fetches = new AtomicInteger();
        final ContentSource everyOtherCorrupt =
                () -> Contents.sending(fetches.incrementAndGet() % 2 == 0 ? CONTENT : CORRUPTED, CONTENT).fetch();
        final var clients = IntStream.range(0, 8).mapToObj(seed -> new FutureTask<>(() -> {
            final var random = new Random(seed);
            var completed = 0;
            for (var round = 0; round < ROUNDS; round++) {
                completed += visit(cache, everyOtherCorrupt, random.nextInt(20)) ? 1 : 0;
                cache.index().evict(TestCache.JAR.key());
            }
            return completed;
        })).toList();
        clients.forEach(client -> Thread.ofVirtual().start(client));
        var completed = 0;
        for (final var client : clients) {
            completed += client.get();
        }
        assertTrue(completed > 0);
        cache.assertNothingLeft();
        final var upstream = new FedUpstream(CONTENT);
        final var first = cache.request(upstream);
        upstream.send(CONTENT);
        cache.fills().request(TestCache.resource("other"), "client", Contents.sending(CONTENT, CONTENT)).open().close();
        upstream.end();
        assertArrayEquals(CONTENT, first.body(), "both places for fills are free again");
        cache.assertNothingLeft();
    }

    /**
     * Many clients and a store that holds less than half of what they ask for, so that content goes while others want
     * it. A content can never be too large here, as none is longer than the quota: the only refusals left are that the
     * running downloads leave no room, and that content went before each of the two times that a request opened it.
     */
    @Test
    void clientsUnderEvictionGetRightContentOrAreToldItIsFull() throws Exception {
        final var contents =
                IntStream.of(0, 1000, 20_000, 40_000, HOLD_BACK, HOLD_BACK + 1, 70_000, 90_000, 100_000, 120_000)
                        .mapToObj(Contents::ofLength).toList();
        final var cache = new TestCache(this.root, TestCache.queueing(4, 4, 4), new StoreLimits(QUOTA, Map.of(), 0));
        final var clients = IntStream.range(0, 16).mapToObj(client -> new FutureTask<>(() -> {
            final var random = new Random(SEED + client);
            var served = 0;
            for (var round = 0; round < 25; round++) {
                final var wanted = random.nextInt(contents.size());
                // Every other content comes without a declared length.
                served += assertServedOrFull(cache, TestCache.resource("r" + wanted), contents.get(wanted),
                        wanted % 2 == 0) ? 1 : 0;
            }
            return served;
        })).toList();
        clients.forEach(client -> Thread.ofVirtual().start(client));
        var served = 0;
        for (final var client : clients) {
            try {
                served += client.get();
            } catch (final ExecutionException e) {
                throw new AssertionError("With seed " + SEED, e);
            }
        }
        cache.assertNothingLeft();
        final var total = served;
        assertTrue(total >= MIN_SERVED, () -> "With seed " + SEED + ": only " + total + " requests served");
        assertEquals(List.of(), cache.errors());
        assertTrue(
                cache.failures().stream().allMatch(
                        failure -> failure instanceof final FillException refusal && refusal.reason() == Reason.BUSY),
                () -> "With seed " + SEED + ": " + cache.failures());
        final var stored = cache.index().contents(Optional.empty());
        assertTrue(stored.values().stream().mapToLong(Long::longValue).sum() <= QUOTA, () -> "With seed " + SEED);
        assertEquals(
                stored.keySet().stream().map(Digest::hex).collect(Collectors.toSet()), cache.filesIn("blobs").stream()
                        .map(file -> String.valueOf(file.getFileName())).collect(Collectors.toSet()),
                () -> "With seed " + SEED);
        final var whole = Contents.ofLength(QUOTA);
        assertArrayEquals(whole,
                new Request(cache.fills().request(TestCache.JAR, "client", Contents.sending(whole, whole))::open)
                        .body(),
                "no room leaked");
        cache.assertNothingLeft();
    }

    /** Returns whether the content was served. */
    private static boolean assertServedOrFull(final TestCache cache, final Resource resource, final byte[] content,
            final boolean declared) throws Exception {
        final ContentSource upstream = () -> new UpstreamResponse(new ByteArrayInputStream(content),
                declared ? OptionalLong.of(content.length) : OptionalLong.empty(), Optional.empty(),
                Set.of(Contents.sha256(content)));
        final var request = new Request(cache.fills().request(resource, "client", upstream)::open);
        final var served = request.succeeded();
        if (served) {
            assertArrayEquals(content, request.body());
        } else {
            assertEquals(Reason.BUSY, request.failure(FillException.class).reason());
        }
        return served;
    }

    /** Reads at most so many times and returns whether that was enough to reach the end. */
    private static boolean visit(final TestCache cache, final ContentSource source, final int reads)
            throws IOException {
        final var received = ByteBuffer.allocate(CONTENT.length);
        var ended = false;
        try (var reader = cache.open(source)) {
            for (var read = 0; read < reads && !ended; read++) {
                received.limit(Math.min(received.capacity(), received.position() + 10_000));
                ended = reader.read(received) < 0;
            }
        } catch (final FillException e) {
            assertTrue(received.position() <= CONTENT.length - HOLD_BACK, e::getMessage);
        }
        assertTrue(!ended || Arrays.equals(CONTENT, received.array()));
        return ended;
    }
}
