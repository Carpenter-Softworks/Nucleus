package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Stored.EXPIRED;
import static de.vptr.nucleus.core.fill.Stored.INDEX;
import static de.vptr.nucleus.core.fill.Stored.NEW;
import static de.vptr.nucleus.core.fill.Stored.OLD;
import static de.vptr.nucleus.core.fill.Stored.REFUSED;
import static de.vptr.nucleus.core.fill.Stored.STALE;
import static de.vptr.nucleus.core.fill.Stored.UNUSED;
import static de.vptr.nucleus.core.fill.Stored.assertRefused;
import static de.vptr.nucleus.core.fill.Stored.assertServed;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.fill.FillException.Reason;

/**
 * How long a request with a stale copy waits for the refresh. The clock stands still until a test passes the time, so
 * nothing depends on how fast the machine is.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RefreshWaitTest {

    /** Short, since a parked request looks at the standing clock again after this long. */
    private static final Duration WAIT = Duration.ofMillis(5);

    @TempDir
    private Path root;

    private TestCache cache() throws Exception {
        final var cache = new TestCache(this.root,
                new FillLimits(9, 9, 9, 9, 99, 99, Duration.ZERO, Duration.ofHours(1), Long.MAX_VALUE, WAIT));
        Stored.store(cache, INDEX, STALE);
        return cache;
    }

    private static Optional<Digest> stored(final TestCache cache) throws Exception {
        return cache.index().find(INDEX.key()).map(entry -> entry.sha256());
    }

    private static void finish(final TestCache cache, final FedUpstream upstream) throws Exception {
        upstream.send(NEW);
        upstream.end();
        cache.assertNothingLeft();
        assertEquals(Optional.of(Contents.sha256(NEW)), stored(cache));
    }

    @Test
    void requestGetsTheCopyOnceTheRefreshHasRunLongEnough() throws Exception {
        final var cache = this.cache();
        final var upstream = new FedUpstream(NEW);
        final var parked = cache.request(INDEX, upstream);
        cache.awaitParked(1);
        assertEquals(0, parked.received().length);
        cache.passTime(WAIT);
        assertArrayEquals(OLD, parked.body());
        // Whoever joins now does not wait at all.
        assertServed(cache, INDEX, UNUSED, false, OLD);
        assertServed(cache, INDEX, UNUSED, true, OLD);
        finish(cache, upstream);
        assertEquals(1, upstream.fetches());
        assertEquals(List.of(), cache.stale(), "nothing has failed");
        assertServed(cache, INDEX, UNUSED, false, NEW);
    }

    /** Only HEADs asked for this refresh, which downloads the content all the same. */
    @Test
    void headGetsTheCopyAndItsRefreshGoesOn() throws Exception {
        final var cache = this.cache();
        final var upstream = new FedUpstream(NEW);
        final var head = cache.describing(INDEX, upstream);
        cache.awaitParked(1);
        cache.passTime(WAIT);
        assertEquals(OLD.length, head.get().length());
        finish(cache, upstream);
    }

    @Test
    void headWaitsForTheRefreshThatIsFastEnough() throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, INDEX, STALE);
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), true, NEW);
        cache.assertNothingLeft();
    }

    /** A request without a copy waits for the outcome. */
    @Test
    void requestWithoutCopyWaitsAsLongAsItTakes() throws Exception {
        final var cache = this.cache();
        cache.index().age(INDEX.key(), EXPIRED);
        final var upstream = new FedUpstream(NEW);
        final var request = cache.request(INDEX, upstream);
        cache.awaitParked(1);
        cache.passTime(WAIT);
        upstream.send(NEW);
        upstream.end();
        assertArrayEquals(NEW, request.body());
        cache.assertNothingLeft();
    }

    /**
     * The fill found the copy expired and passes its content on as it arrives. A request that still found it stale,
     * later than the limit, is told of the new content alone.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void arrivingContentIsNotReplacedByTheCopy(final boolean head) throws Exception {
        final var cache = this.cache();
        cache.index().age(INDEX.key(), EXPIRED);
        final var upstream = new FedUpstream(NEW);
        final var first = cache.request(INDEX, upstream);
        // The fill reads the body, and none of the new content is released.
        upstream.send(NEW, 0, 0);
        // Stale again.
        cache.index().age(INDEX.key(), EXPIRED.negated());
        cache.passTime(WAIT);
        if (head) {
            assertEquals(NEW.length, cache.describing(INDEX, UNUSED).get().length());
        }
        final var late = head ? first : cache.request(INDEX, UNUSED);
        if (!head) {
            // A reader here would be one of the copy: nothing of the new content is released yet.
            TestCache.await(() -> cache.fills().waitingThreads() == 2 || cache.fills().openReaders() > 0
                    || late.received().length > 0);
        }
        assertEquals(0, cache.fills().openReaders());
        upstream.send(NEW);
        upstream.end();
        assertArrayEquals(NEW, first.body());
        assertArrayEquals(NEW, late.body());
        cache.assertNothingLeft();
    }

    /** One place for fills, and longer to wait for it than for the copy. */
    private TestCache cacheOfOnePlace() throws Exception {
        final var cache = new TestCache(this.root,
                new FillLimits(1, 9, 9, 9, 99, 99, Duration.ofHours(1), Duration.ofHours(1), Long.MAX_VALUE, WAIT));
        Stored.store(cache, INDEX, STALE);
        return cache;
    }

    /** Lets the fill that holds the place end, and its request. */
    private static void release(final FedUpstream holder, final Request holding) throws Exception {
        holder.send(NEW, 1, NEW.length);
        holder.end();
        assertArrayEquals(NEW, holding.body());
    }

    @Test
    void refreshGivenUpWithoutPlaceIsToldOnceTheCopyWasDue() throws Exception {
        final var cache = this.cacheOfOnePlace();
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(holder);
        holder.send(NEW, 0, 1);
        final var fetchedAt = cache.index().find(INDEX.key()).orElseThrow().fetchedAt();
        final var request = cache.request(INDEX, UNUSED);
        cache.awaitQueued();
        cache.passTime(WAIT);
        assertArrayEquals(OLD, request.body());
        cache.awaitLastFillOver();
        assertEquals(1, cache.stale().size());
        assertEquals(INDEX.key(), cache.stale().getFirst().key());
        assertEquals(fetchedAt, cache.stale().getFirst().fetchedAt());
        assertEquals(Reason.BUSY, ((FillException) cache.stale().getFirst().cause()).reason());
        release(holder, holding);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.failures());
    }

    @Test
    void refreshGivenUpBeforeTheCopyWasDueIsNotTold() throws Exception {
        final var cache = this.cacheOfOnePlace();
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(holder);
        holder.send(NEW, 0, 1);
        final var leaving = cache.fills().request(INDEX, "client", UNUSED);
        final var reading = new Request(leaving::open);
        cache.awaitQueued();
        leaving.close();
        reading.failure(AsynchronousCloseException.class);
        cache.awaitLastFillOver();
        release(holder, holding);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.stale());
        assertEquals(List.of(), cache.failures());
    }

    @Test
    void lastingFailureAfterTheCopyWasHandedOutIsToldAndAskedAgain() throws Exception {
        final var cache = this.cache();
        final var failing = new Checkpoint();
        final ContentSource refusing = () -> {
            failing.run();
            throw new IOException("upstream.example: 403");
        };
        final var request = cache.request(INDEX, refusing);
        cache.awaitParked(1);
        cache.passTime(WAIT);
        assertArrayEquals(OLD, request.body());
        failing.open();
        cache.assertNothingLeft();
        assertEquals(List.of("upstream.example: 403"), cache.failures().stream().map(Throwable::getMessage).toList());
        assertRefused(cache, INDEX, refusing, false, Reason.FAILED);
        cache.assertNothingLeft();
        assertEquals(2, cache.failures().size());
        assertEquals(List.of(), cache.stale());
    }

    @Test
    void refusedContentAfterTheCopyWasHandedOutIsToldAsRefreshThatFailed() throws Exception {
        final var cache = this.cache();
        final var failing = new Checkpoint();
        final var request = cache.request(INDEX, () -> {
            failing.run();
            return REFUSED.fetch();
        });
        cache.awaitParked(1);
        cache.passTime(WAIT);
        assertArrayEquals(OLD, request.body());
        failing.open();
        cache.assertNothingLeft();
        assertEquals(1, cache.stale().size());
        assertEquals(List.of(), cache.failures());
    }

    /** The request does not get the file that is gone once more, but waits for the fill that it had joined. */
    @Test
    void copyEvictedWhileRequestsWaitIsNotHandedOutAgain() throws Exception {
        final var cache = this.cache();
        final var upstream = new FedUpstream(NEW);
        final var request = cache.request(INDEX, upstream);
        cache.awaitParked(1);
        // Evicted only once the fill reads the body, and so has found the copy. Without one it would pass its content
        // on as it arrives, and the request would wait for that.
        upstream.send(NEW, 0, 0);
        Stored.evict(cache, INDEX);
        final var searched = new Checkpoint();
        cache.index().afterNextFind(searched);
        cache.passTime(WAIT);
        // It looks again, since the file that it was given is gone.
        searched.awaitArrival();
        searched.open();
        cache.awaitParked(1);
        upstream.send(NEW);
        upstream.end();
        assertArrayEquals(NEW, request.body());
        cache.assertNothingLeft();
        assertEquals(Optional.of(Contents.sha256(NEW)), stored(cache));
        assertEquals(1, upstream.fetches());
        assertEquals(List.of(), cache.failures());
    }
}
