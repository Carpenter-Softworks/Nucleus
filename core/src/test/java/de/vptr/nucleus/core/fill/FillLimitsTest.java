package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FillLimitsTest {

    @ParameterizedTest
    @CsvSource({ "0, 1, 1, 1, 1, PT0S, PT0S, 0, PT0S", "1, 0, 1, 1, 1, PT0S, PT0S, 0, PT0S",
            "1, 1, 0, 1, 1, PT0S, PT0S, 0, PT0S", "1, 1, 1, 0, 1, PT0S, PT0S, 0, PT0S",
            "1, 1, 1, 1, -1, PT0S, PT0S, 0, PT0S", "1, 1, 1, 1, 1, PT-1S, PT0S, 0, PT0S",
            "1, 1, 1, 1, 1, PT0S, PT-1S, 0, PT0S", "1, 1, 1, 1, 1, PT0S, PT0S, -1, PT0S",
            "1, 1, 1, 1, 1, PT0S, PT0S, 0, PT-1S" })
    void everyLimitIsChecked(final int fills, final int perClient, final int perUpstream, final int pending,
            final int readers, final Duration wait, final Duration duration, final long bytes, final Duration refresh) {
        assertThrows(IllegalArgumentException.class,
                () -> new FillLimits(fills, perClient, perUpstream, pending, readers, wait, duration, bytes, refresh));
    }

    @Test
    void smallestLimitsAreAllowed() {
        assertDoesNotThrow(() -> new FillLimits(1, 1, 1, 1, 1, Duration.ZERO, Duration.ZERO, 0, Duration.ZERO));
    }

    @Test
    void defaultsLeaveRoomForOthersAndAnswerInTime() {
        final var defaults = FillLimits.defaults();
        assertEquals(defaults.fillsPerUpstream(), 2 * defaults.fillsPerClient());
        assertEquals(defaults.fills(), 2 * defaults.fillsPerUpstream());
        assertTrue(defaults.admissionWait().compareTo(Duration.ofSeconds(15)) < 0, "pip waits 15 s");
        assertEquals(Duration.ofSeconds(5), defaults.refreshWait());
    }
}
