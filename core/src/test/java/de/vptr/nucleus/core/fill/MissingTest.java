package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.store.ResourceKey;

class MissingTest {

    private static final long MINUTE = Duration.ofMinutes(1).toNanos();

    /** About to overflow, as a clock that is compared by its difference may. */
    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 1);
    private final Missing missing = new Missing(this.nanos::get);

    private static ResourceKey key(final int number) {
        return TestCache.resource("r" + number).key();
    }

    @Test
    void forgetsAfterMinute() {
        this.missing.add(key(1));
        this.nanos.addAndGet(MINUTE - 1);
        assertTrue(this.missing.contains(key(1)));
        assertFalse(this.missing.contains(key(2)));
        this.nanos.incrementAndGet();
        assertFalse(this.missing.contains(key(1)));
    }

    @Test
    void dropsTheOldestBeyondItsBound() {
        for (var number = 0; number < 4096; number++) {
            this.missing.add(key(number));
        }
        assertTrue(this.missing.contains(key(0)));
        // Added again, the first is the newest, and the second the oldest.
        this.missing.add(key(0));
        this.missing.add(key(4096));
        assertTrue(this.missing.contains(key(0)));
        assertFalse(this.missing.contains(key(1)));
        assertTrue(this.missing.contains(key(2)));
        assertTrue(this.missing.contains(key(4096)));
    }
}
