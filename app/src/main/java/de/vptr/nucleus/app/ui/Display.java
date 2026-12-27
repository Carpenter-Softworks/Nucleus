package de.vptr.nucleus.app.ui;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/** How the UI writes values. */
final class Display {

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);
    /** The units of 1024 to the power of their place here, counted from one. */
    private static final List<String> SIZE_UNITS = List.of("KiB", "MiB", "GiB", "TiB");

    private Display() {
    }

    /** In UTC, to the second. */
    static String time(final Instant time) {
        return TIME.format(time);
    }

    /** In the largest unit up to TiB that divides the size evenly, else in bytes. */
    static String size(final long bytes) {
        for (var power = SIZE_UNITS.size(); power > 0 && bytes != 0; power--) {
            final var unit = 1L << (10 * power);
            if (bytes % unit == 0) {
                return bytes / unit + " " + SIZE_UNITS.get(power - 1);
            }
        }
        return bytes + (bytes == 1 ? " byte" : " bytes");
    }

    /**
     * A stored amount: in the largest unit up to TiB that is at most the amount, with one decimal that is rounded down,
     * below 1 KiB in bytes.
     */
    static String amount(final long bytes) {
        for (var power = SIZE_UNITS.size(); power > 0; power--) {
            final var unit = 1L << (10 * power);
            if (bytes >= unit) {
                return bytes / unit + "." + bytes % unit * 10 / unit + " " + SIZE_UNITS.get(power - 1);
            }
        }
        return size(bytes);
    }

    /** What marks content that a deny rule covers; empty if none does. */
    static String denial(final Optional<String> rule) {
        return rule.map(covering -> "denied by " + covering).orElse("");
    }

    /** In the largest unit up to days that divides the whole seconds evenly; zero is in seconds. */
    static String duration(final Duration duration) {
        final var seconds = duration.toSeconds();
        final var unit = Stream.of(ChronoUnit.DAYS, ChronoUnit.HOURS, ChronoUnit.MINUTES)
                .filter(larger -> seconds != 0 && seconds % larger.getDuration().toSeconds() == 0).findFirst()
                .orElse(ChronoUnit.SECONDS);
        final var count = seconds / unit.getDuration().toSeconds();
        final var plural = unit.name().toLowerCase(Locale.ROOT);
        return count + " " + (count == 1 ? plural.substring(0, plural.length() - 1) : plural);
    }
}
