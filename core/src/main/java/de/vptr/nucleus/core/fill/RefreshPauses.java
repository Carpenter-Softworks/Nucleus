package de.vptr.nucleus.core.fill;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Pauses the refreshes of a repository for 30 seconds after one could not reach the upstreams. Then one refresh may try
 * in each further 30 seconds, until an upstream answers. Safe for concurrent use.
 */
final class RefreshPauses {

    private static final long PAUSE = Duration.ofSeconds(30).toNanos();

    private final LongSupplier nanoClock;
    /** When the pause of each paused repository began. */
    private final Map<String, Long> since = new ConcurrentHashMap<>();

    RefreshPauses(final LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /** Whether less than 30 seconds have passed since the pause began. Looking claims no try. */
    boolean isPaused(final String repository) {
        final var began = this.since.get(repository);
        return began != null && this.nanoClock.getAsLong() - began < PAUSE;
    }

    /**
     * Whether to ask the upstream now. A caller that gets true after a pause has begun the next one, so a trial that
     * never reports needs no release.
     */
    boolean mayRefresh(final String repository) {
        final var began = this.since.get(repository);
        if (began == null) {
            return true;
        }
        final var now = this.nanoClock.getAsLong();
        return now - began >= PAUSE && this.since.replace(repository, began, now);
    }

    /** Begins a pause. One that has begun is not prolonged, so that its trial comes when it is due. */
    void unreachable(final String repository) {
        this.since.putIfAbsent(repository, this.nanoClock.getAsLong());
    }

    void answered(final String repository) {
        this.since.remove(repository);
    }
}
