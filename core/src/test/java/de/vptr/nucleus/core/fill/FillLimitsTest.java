package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FillLimitsTest {

    @ParameterizedTest
    @CsvSource({ "0, 1, 1, 1, 1, PT0S, PT0S, 0", "1, 0, 1, 1, 1, PT0S, PT0S, 0", "1, 1, 0, 1, 1, PT0S, PT0S, 0",
            "1, 1, 1, 0, 1, PT0S, PT0S, 0", "1, 1, 1, 1, -1, PT0S, PT0S, 0", "1, 1, 1, 1, 1, PT-1S, PT0S, 0",
            "1, 1, 1, 1, 1, PT0S, PT-1S, 0", "1, 1, 1, 1, 1, PT0S, PT0S, -1" })
    void everyLimitIsChecked(final int fills, final int perClient, final int perUpstream, final int pending,
            final int readers, final Duration wait, final Duration duration, final long bytes) {
        assertThrows(IllegalArgumentException.class,
                () -> new FillLimits(fills, perClient, perUpstream, pending, readers, wait, duration, bytes));
    }

    @Test
    void smallestLimitsAreAllowed() {
        assertDoesNotThrow(() -> new FillLimits(1, 1, 1, 1, 1, Duration.ZERO, Duration.ZERO, 0));
    }

    @Test
    void oneClientOrUpstreamTakesAtMostHalfByDefault() {
        final var defaults = FillLimits.defaults();
        assertEquals(defaults.fills(), 2 * defaults.fillsPerClient());
        assertEquals(defaults.fills(), 2 * defaults.fillsPerUpstream());
    }
}
