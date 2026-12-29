package de.vptr.nucleus.core.config;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.regex.Pattern;

/** The numbers of the configuration file, most of them with a unit. */
final class Quantities {

    private static final Pattern SIZE = Pattern.compile("(0*[1-9][0-9]*) (MiB|GiB|TiB)");
    private static final Pattern DURATION = Pattern.compile("([0-9]{1,4}) (second|minute|hour|day)s?");

    private static final Pattern COUNT = Pattern.compile("[1-9][0-9]{0,3}");

    private Quantities() {
    }

    /** A whole number from 1 to 9999. */
    static int count(final YamlNode node) {
        final var text = node.text();
        if (!COUNT.matcher(text).matches()) {
            throw node.error("must be a whole number from 1 to 9999");
        }
        return Integer.parseInt(text);
    }

    /** A size such as {@code 20 GiB}, in bytes. */
    static long size(final YamlNode node) {
        final var size = SIZE.matcher(node.text());
        if (!size.matches()) {
            throw node.error("must be a whole number of MiB, GiB or TiB above zero, such as 20 GiB");
        }
        final var unit = switch (size.group(2)) {
            case "MiB" -> 1L << 20;
            case "GiB" -> 1L << 30;
            default -> 1L << 40;
        };
        try {
            return Math.multiplyExact(Long.parseLong(size.group(1)), unit);
        } catch (final NumberFormatException | ArithmeticException _) { // the former quotes the digits
            throw node.error("is too large");
        }
    }

    /** A duration such as {@code 10 minutes}. */
    static Duration duration(final YamlNode node) {
        final var duration = DURATION.matcher(node.text());
        if (!duration.matches()) {
            throw node.error("must be a whole number of up to four digits of seconds, minutes, hours or days,"
                    + " such as 10 minutes");
        }
        return Duration.of(Long.parseLong(duration.group(1)),
                ChronoUnit.valueOf(duration.group(2).toUpperCase(Locale.ROOT) + "S"));
    }
}
