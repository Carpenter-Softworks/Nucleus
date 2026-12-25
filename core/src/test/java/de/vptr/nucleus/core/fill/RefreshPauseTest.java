package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Stored.GONE;
import static de.vptr.nucleus.core.fill.Stored.INDEX;
import static de.vptr.nucleus.core.fill.Stored.NEW;
import static de.vptr.nucleus.core.fill.Stored.OLD;
import static de.vptr.nucleus.core.fill.Stored.STALE;
import static de.vptr.nucleus.core.fill.Stored.UNREACHABLE;
import static de.vptr.nucleus.core.fill.Stored.UNUSED;
import static de.vptr.nucleus.core.fill.Stored.assertRefused;
import static de.vptr.nucleus.core.fill.Stored.assertServed;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StoreLimits;
import de.vptr.nucleus.core.upstream.BrokenBodyException;

/** After an upstream could not be reached, what a repository's stale copies are asked of it. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RefreshPauseTest {

    private static final Duration PAUSE = Duration.ofSeconds(30);

    @TempDir
    private Path root;

    /** One place for fills, and a long wait for it, so that a test can keep a fill from getting one. */
    private TestCache cache() throws Exception {
        final var cache = new TestCache(this.root, TestCache.queueing(1, 9, 9));
        Stored.store(cache, INDEX, STALE);
        return cache;
    }

    /** Fails a refresh, so that the pause begins, and lets it pass. */
    private static void pauseAndWait(final TestCache cache) throws Exception {
        assertServed(cache, INDEX, UNREACHABLE, false, OLD);
        cache.passTime(PAUSE);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void staleCopyIsServedWithoutAskingUntilOneTriesAgain(final boolean head) throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, UNREACHABLE, head, OLD);
        cache.passTime(PAUSE.minusNanos(1));
        assertServed(cache, INDEX, UNUSED, head, OLD);
        cache.assertNothingLeft();
        assertEquals(1, cache.stale().size(), "nothing to log without asking");
        cache.passTime(Duration.ofNanos(1));
        assertServed(cache, INDEX, UNREACHABLE, head, OLD);
        assertEquals(2, cache.stale().size());
        assertServed(cache, INDEX, UNUSED, head, OLD);
        cache.passTime(PAUSE);
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), head, NEW);
        cache.awaitFillsOver();
        cache.index().age(INDEX.key(), STALE);
        // The answer ended the pause.
        assertServed(cache, INDEX, Contents.sending(OLD, OLD), head, OLD);
        cache.assertNothingLeft();
    }

    @Test
    void contentThatIsNotStoredIsAskedForAllTheSame() throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, UNREACHABLE, false, OLD);
        assertArrayEquals(NEW, cache.request(Contents.sending(NEW, NEW)).body());
        cache.awaitFillsOver();
        // And what it was answered ends the pause.
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
    }

    /** Clients choose what is not stored, so one could hold back every update with a path that always fails. */
    @Test
    void failureWithoutStaleCopyNeitherBeginsNorProlongsPause() throws Exception {
        final var cache = this.cache();
        final var other = TestCache.resource("other");
        assertRefused(cache, other, UNREACHABLE, false, Reason.FAILED);
        cache.awaitFillsOver();
        assertServed(cache, INDEX, UNREACHABLE, false, OLD);
        cache.passTime(PAUSE.minusNanos(1));
        assertRefused(cache, other, UNREACHABLE, false, Reason.FAILED);
        cache.awaitFillsOver();
        cache.passTime(Duration.ofNanos(1));
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
        assertEquals(1, cache.stale().size(), "the refresh was asked for both times");
    }

    @Test
    void refusedTrialEndsThePause() throws Exception {
        final var cache = this.cache();
        pauseAndWait(cache);
        final ContentSource refusing = () -> {
            throw new IOException("upstream.example: 403");
        };
        assertRefused(cache, INDEX, refusing, false, Reason.FAILED);
        cache.awaitFillsOver();
        assertRefused(cache, INDEX, refusing, false, Reason.FAILED);
        cache.assertNothingLeft();
    }

    /** A defect says nothing about the upstream, so the pause that the trial began goes on. */
    @Test
    void defectDoesNotEndThePause() throws Exception {
        final var cache = this.cache();
        pauseAndWait(cache);
        assertRefused(cache, INDEX, () -> {
            throw new IllegalStateException("bug");
        }, false, Reason.FAILED);
        cache.awaitFillsOver();
        assertServed(cache, INDEX, UNUSED, false, OLD);
        cache.assertNothingLeft();
    }

    /** Content of another repository, so that what it is answered ends no pause of this one. */
    private static Resource elsewhere(final String path) {
        final var here = TestCache.resource(path);
        return new Resource(new ResourceKey("snapshots", here.key().upstream(), path), here.freshness(),
                here.minimum());
    }

    /** Runs what is given while a fill for other content holds the only place. */
    private static void whileNoPlace(final TestCache cache, final Resource other, final Executable action)
            throws Throwable {
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(other, holder);
        holder.send(NEW, 0, 1);
        action.execute();
        holder.send(NEW, 1, NEW.length);
        holder.end();
        assertArrayEquals(NEW, holding.body());
        cache.awaitFillsOver();
    }

    @Test
    void noPlaceForTheFillNeitherBeginsPauseNorUsesUpTheTry() throws Throwable {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
        Stored.store(cache, INDEX, STALE);
        whileNoPlace(cache, TestCache.resource("first"), () -> {
            assertServed(cache, INDEX, UNUSED, false, OLD);
            assertServed(cache, INDEX, UNUSED, false, OLD);
            assertEquals(2, cache.stale().size(), "no pause began, so both looked for a place");
        });
        pauseAndWait(cache);
        whileNoPlace(cache, elsewhere("second"), () -> {
            assertServed(cache, INDEX, UNUSED, false, OLD);
            assertServed(cache, INDEX, UNUSED, false, OLD);
            assertEquals(5, cache.stale().size(), "neither claimed the try, so both looked for a place");
        });
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
    }

    @Test
    void clientWithoutFreePlaceDoesNotUseUpTheTry() throws Exception {
        final var cache = new TestCache(this.root, TestCache.queueing(9, 1, 9));
        Stored.store(cache, INDEX, STALE);
        pauseAndWait(cache);
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(elsewhere("big"), holder);
        holder.send(NEW, 0, 1);
        final var first = cache.fills().request(INDEX, "client", UNUSED);
        final var reading = new Request(first::open);
        cache.awaitQueued();
        first.close();
        reading.failure(AsynchronousCloseException.class);
        cache.awaitLastFillOver();
        final var other = cache.fills().request(INDEX, "other", Contents.sending(NEW, NEW));
        assertArrayEquals(NEW, new Request(other::open).body());
        holder.send(NEW, 1, NEW.length);
        holder.end();
        assertArrayEquals(NEW, holding.body());
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.failures());
    }

    @Test
    void onlyTheFirstRefreshToGetPlaceTriesAfterThePause() throws Throwable {
        final var cache = this.cache();
        final var second = TestCache.resource("second", INDEX.freshness().orElseThrow());
        Stored.store(cache, second, STALE);
        pauseAndWait(cache);
        final var asked = new AtomicInteger();
        final ContentSource failing = () -> {
            asked.incrementAndGet();
            return UNREACHABLE.fetch();
        };
        final var waiting = new ArrayList<Request>();
        whileNoPlace(cache, elsewhere("big"), () -> {
            waiting.add(cache.request(INDEX, failing));
            cache.awaitQueued(1);
            waiting.add(cache.request(second, failing));
            cache.awaitQueued(2);
        });
        for (final var request : waiting) {
            assertArrayEquals(OLD, request.body());
        }
        assertEquals(1, asked.get());
        assertEquals(2, cache.stale().size(), "nothing to log without asking");
        assertServed(cache, INDEX, UNUSED, false, OLD);
        cache.assertNothingLeft();
    }

    /** What the upstream can answer a try with, other than new content, and the path that is asked for. */
    private static Stream<Arguments> answers() {
        final ContentSource atFallback = () -> {
            throw FillException.notFoundAtFallback("mirror.example: 404");
        };
        return Stream.of(Arguments.of("index", Stored.breaking(new BrokenBodyException("upstream.example: stalled"))),
                Arguments.of("removed", GONE), Arguments.of("index", atFallback));
    }

    @ParameterizedTest
    @MethodSource("answers")
    void everyAnswerEndsThePause(final String path, final ContentSource answer) throws Exception {
        final var cache = this.cache();
        final var asked = TestCache.resource(path, INDEX.freshness().orElseThrow());
        if (!asked.equals(INDEX)) {
            Stored.store(cache, asked, STALE);
        }
        pauseAndWait(cache);
        cache.request(asked, answer).succeeded();
        cache.awaitFillsOver();
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
    }

    @Test
    void answerWithoutRoomInTheStoreEndsThePause() throws Exception {
        final var quota = 4 * Contents.HOLD_BACK;
        final var cache = new TestCache(this.root, TestCache.limits(9, 99, 99, Long.MAX_VALUE),
                new StoreLimits(quota, Map.of(), 0));
        Stored.store(cache, INDEX, STALE);
        pauseAndWait(cache);
        final var holder = new FedUpstream(OptionalLong.of(quota - 500));
        final var holding = cache.request(elsewhere("big"), holder);
        holder.send(NEW, 0, 1);
        assertServed(cache, INDEX, Contents.sending(OLD, OLD), false, OLD);
        holder.feed((buffer, offset) -> {
            throw new IOException("Enough");
        });
        holding.failure(FillException.class);
        cache.awaitFillsOver();
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
    }

    /** The pause ends with the answer, not with the last byte of its content. */
    @Test
    void contentStillArrivingHasEndedThePause() throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, INDEX, STALE);
        final var second = TestCache.resource("second", INDEX.freshness().orElseThrow());
        Stored.store(cache, second, STALE);
        pauseAndWait(cache);
        final var upstream = new FedUpstream(NEW);
        final var request = cache.request(INDEX, upstream);
        upstream.send(NEW, 0, 1);
        assertServed(cache, second, Contents.sending(NEW, NEW), false, NEW);
        upstream.send(NEW, 1, NEW.length);
        upstream.end();
        assertArrayEquals(NEW, request.body());
        cache.assertNothingLeft();
    }
}
