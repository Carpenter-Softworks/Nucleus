package de.vptr.nucleus.e2e;

import java.util.Locale;

/**
 * How the upstream answers, chosen by the first segment of a request's path. A file of up to 64 KiB is sent as it is,
 * except under {@link #MOVED}: nucleus verifies it before it answers, and the tests are about answers that had begun.
 * It runs in the upstream's container, which has nothing but the JDK.
 */
enum Behaviour {

    /** The file as it is. */
    PLAIN,
    /** The file with one wrong byte in its second half. */
    CORRUPT,
    /** Half of the file, then the end of the connection, every time. */
    TRUNCATED,
    /** Like {@link #TRUNCATED} for the first request of a path, and like {@link #PLAIN} after it. */
    INTERRUPTED,
    /** A redirect to the same file under {@link #PLAIN} on the host {@code files}. */
    MOVED;

    /** The first segment of the paths that are answered this way. */
    String segment() {
        return this.name().toLowerCase(Locale.ROOT);
    }
}
