package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.store.Resource;

/**
 * Requests that come and go at the moment a fill changes. The tests that fix the order prove one interleaving each; the
 * others run into whichever comes and check what must hold in all of them.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FillRaceTest {

    private static final int ROUNDS = 200;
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

    /** The request looks into the index before the content is published, and for a fill after that. */
    @Test
    void lateRequestDoesNotFetchAgain() throws Exception {
        final var cache = new TestCache(this.root);
        final var searched = new Checkpoint();
        cache.index().afterNextFind(searched);
        final var late = cache.request(UNUSED);
        searched.awaitArrival();
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        cache.awaitFillsOver();
        searched.open();
        assertArrayEquals(CONTENT, late.body());
        cache.assertNothingLeft();
    }

    /** The same, except that the fill is still there: the content is published and its readers do not know yet. */
    @Test
    void requestJoiningPublishedFillGetsItsContent() throws Exception {
        final var cache = new TestCache(this.root);
        final var searched = new Checkpoint();
        cache.index().afterNextFind(searched);
        final var late = cache.request(UNUSED);
        searched.awaitArrival();
        final var published = new Checkpoint();
        cache.index().afterPublish(published);
        final var early = cache.request(Contents.sending(CONTENT, CONTENT));
        published.awaitArrival();
        searched.open();
        cache.awaitParked(2);
        published.open();
        assertArrayEquals(CONTENT, early.body());
        assertArrayEquals(CONTENT, late.body());
        cache.assertNothingLeft();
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
