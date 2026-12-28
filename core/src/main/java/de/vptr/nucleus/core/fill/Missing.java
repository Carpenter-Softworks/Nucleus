package de.vptr.nucleus.core.fill;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.SequencedMap;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.store.ResourceKey;

/**
 * Remembers for a minute what the first mirror said that it does not have, unless {@link FillException#atFallback}.
 * Clients choose the paths, so there is a bound on how many, and the oldest goes first. Safe for concurrent use.
 */
final class Missing {

    private static final long TIME = Duration.ofMinutes(1).toNanos();
    private static final int MAX = 4096;

    private final LongSupplier nanoClock;
    /** When each was remembered, the oldest first. */
    private final SequencedMap<ResourceKey, Long> since = new LinkedHashMap<>();

    Missing(final LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    synchronized void add(final ResourceKey key) {
        // Removed first, so that it counts as the newest again.
        this.since.remove(key);
        this.since.put(key, this.nanoClock.getAsLong());
        if (this.since.size() > MAX) {
            this.since.pollFirstEntry();
        }
    }

    synchronized boolean contains(final ResourceKey key) {
        final var added = this.since.get(key);
        return added != null && this.nanoClock.getAsLong() - added < TIME;
    }
}
