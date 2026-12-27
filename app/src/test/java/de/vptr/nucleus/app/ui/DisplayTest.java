package de.vptr.nucleus.app.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DisplayTest {

    @Test
    void writesTimeInUtcToTheSecond() {
        assertEquals("2026-12-27 04:26:07 UTC", Display.time(Instant.parse("2026-12-27T05:26:07.999+01:00")));
    }

    @ParameterizedTest
    @CsvSource({ "0, 0 bytes", "1, 1 byte", "5, 5 bytes", "1023, 1023 bytes", "1024, 1 KiB", "1025, 1025 bytes",
            "1536, 1536 bytes", "1048576, 1 MiB", "1610612736, 1536 MiB", "214748364800, 200 GiB",
            "1099511627776, 1 TiB", "2251799813685248, 2048 TiB" })
    void writesSize(final long bytes, final String written) {
        assertEquals(written, Display.size(bytes));
    }

    /** 1023.99 KiB stays below 1024, and the largest unit is TiB. */
    @ParameterizedTest
    @CsvSource({ "0, 0 bytes", "1, 1 byte", "1023, 1023 bytes", "1024, 1.0 KiB", "1126, 1.0 KiB", "1127, 1.1 KiB",
            "1048575, 1023.9 KiB", "1048576, 1.0 MiB", "1181116007, 1.1 GiB", "1099511627775, 1023.9 GiB",
            "1099511627776, 1.0 TiB", "2251799813685248, 2048.0 TiB", "9223372036854775807, 8388607.9 TiB" })
    void writesStoredAmount(final long bytes, final String written) {
        assertEquals(written, Display.amount(bytes));
    }

    @Test
    void writesDenialByItsRule() {
        assertEquals("", Display.denial(Optional.empty()));
        assertEquals("denied by g/a", Display.denial(Optional.of("g/a")));
    }

    @ParameterizedTest
    @CsvSource({ "0, 0 seconds", "1, 1 second", "59, 59 seconds", "60, 1 minute", "90, 90 seconds", "600, 10 minutes",
            "3600, 1 hour", "5400, 90 minutes", "7200, 2 hours", "86400, 1 day", "90000, 25 hours", "172800, 2 days" })
    void writesDuration(final long seconds, final String written) {
        assertEquals(written, Display.duration(Duration.ofSeconds(seconds)));
    }
}
