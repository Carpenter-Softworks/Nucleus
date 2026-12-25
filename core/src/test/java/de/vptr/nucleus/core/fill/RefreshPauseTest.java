package de.vptr.nucleus.core.fill;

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
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.fill.FillException.Reason;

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
        assertRefused(cache, INDEX, () -> {
            throw new IOException("upstream.example: 403");
        }, false, Reason.FAILED);
        cache.awaitFillsOver();
        assertRefused(cache, INDEX, () -> {
            throw new IOException("upstream.example: 403");
        }, false, Reason.FAILED);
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

    /** Runs what is given while a fill for other content holds the only place. */
    private static void whileNoPlace(final TestCache cache, final String path, final Executable action)
            throws Throwable {
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(TestCache.resource(path), holder);
        holder.send(NEW, 0, 1);
        action.execute();
        holder.send(NEW, 1, NEW.length);
        holder.end();
        assertArrayEquals(NEW, holding.body());
        cache.awaitFillsOver();
    }

    @Test
    void noPlaceForTheFillNeitherBeginsNorEndsPause() throws Throwable {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
        Stored.store(cache, INDEX, STALE);
        // Checked before the other fill ends, since what that one is answered ends any pause.
        whileNoPlace(cache, "first", () -> {
            assertServed(cache, INDEX, UNUSED, false, OLD);
            assertServed(cache, INDEX, UNUSED, false, OLD);
            assertEquals(2, cache.stale().size(), "no pause began, so both looked for a place");
        });
        pauseAndWait(cache);
        whileNoPlace(cache, "second", () -> {
            // The trial finds no place, and the pause that it began goes on.
            assertServed(cache, INDEX, UNUSED, false, OLD);
            assertServed(cache, INDEX, UNUSED, false, OLD);
            assertEquals(4, cache.stale().size(), "only the trial looked for a place");
        });
        cache.assertNothingLeft();
    }

    /** The trial waits for a place until its client leaves. */
    @Test
    void givenUpTrialDoesNotEndThePause() throws Exception {
        final var cache = this.cache();
        pauseAndWait(cache);
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(holder);
        holder.send(NEW, 0, 1);
        final var trial = cache.fills().request(INDEX, "client", UNUSED);
        final var reading = new Request(trial::open);
        TestCache.await(() -> cache.fills().pendingRequests() == 1);
        cache.awaitQueued();
        trial.close();
        reading.failure(AsynchronousCloseException.class);
        cache.awaitLastFillOver();
        assertServed(cache, INDEX, UNUSED, false, OLD);
        holder.send(NEW, 1, NEW.length);
        holder.end();
        assertArrayEquals(NEW, holding.body());
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.failures());
    }
}
