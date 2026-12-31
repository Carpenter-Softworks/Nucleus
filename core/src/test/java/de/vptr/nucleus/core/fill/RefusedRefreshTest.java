package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Stored.INDEX;
import static de.vptr.nucleus.core.fill.Stored.NEW;
import static de.vptr.nucleus.core.fill.Stored.OLD;
import static de.vptr.nucleus.core.fill.Stored.REFUSED;
import static de.vptr.nucleus.core.fill.Stored.STALE;
import static de.vptr.nucleus.core.fill.Stored.UNUSED;
import static de.vptr.nucleus.core.fill.Stored.assertRefused;
import static de.vptr.nucleus.core.fill.Stored.assertServed;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.fill.FillException.Reason;

/** After a refresh that ended in refused content, what is asked of the upstream for that path. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RefusedRefreshTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);

    @TempDir
    private Path root;

    private TestCache cache() throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, INDEX, STALE);
        return cache;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void staleCopyIsServedWithoutAskingForMinute(final boolean head) throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, REFUSED, head, OLD);
        cache.passTime(MINUTE.minusNanos(1));
        assertServed(cache, INDEX, UNUSED, head, OLD);
        cache.assertNothingLeft();
        assertEquals(1, cache.stale().size(), "nothing to log without asking");
        cache.passTime(Duration.ofNanos(1));
        assertServed(cache, INDEX, REFUSED, head, OLD);
        assertEquals(2, cache.stale().size());
        cache.passTime(MINUTE);
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), head, NEW);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.failures());
    }

    @Test
    void otherPathOfTheRepositoryIsAskedFor() throws Exception {
        final var cache = this.cache();
        final var other = TestCache.resource("other", INDEX.freshness().orElseThrow());
        Stored.store(cache, other, STALE);
        assertServed(cache, INDEX, REFUSED, false, OLD);
        assertServed(cache, other, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
    }

    /** Clients choose those paths, so nothing is remembered of them. */
    @Test
    void pathWithoutStaleCopyIsAskedForEachTime() throws Exception {
        final var cache = this.cache();
        final var other = TestCache.resource("other", INDEX.freshness().orElseThrow());
        assertRefused(cache, other, REFUSED, false, Reason.FAILED);
        cache.awaitFillsOver();
        assertRefused(cache, other, REFUSED, false, Reason.FAILED);
        cache.awaitFillsOver();
        assertEquals(2, cache.failures().size());
        Stored.store(cache, other, STALE);
        assertServed(cache, other, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void copyEvictedWithinTheMinuteIsFetchedAgain(final boolean head) throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, REFUSED, head, OLD);
        cache.awaitFillsOver();
        Stored.evict(cache, INDEX);
        // Short, so that a HEAD too learns its digest.
        final var fetched = Contents.ofLength(500);
        assertServed(cache, INDEX, Contents.sending(fetched, fetched), head, fetched);
        cache.assertNothingLeft();
    }
}
