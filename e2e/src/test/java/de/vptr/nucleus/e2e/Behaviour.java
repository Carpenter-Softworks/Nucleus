package de.vptr.nucleus.e2e;

import java.util.Locale;

/**
 * How the upstream answers, chosen by the first segment of a request's path. A file of up to 64 KiB is sent as it is,
 * except under {@link #MOVED}, {@link #UNAVAILABLE} and {@link #CHALLENGED}: nucleus verifies it before it answers, and
 * the tests are about answers that had begun. It runs in the upstream's container, which has nothing but the JDK.
 */
enum Behaviour {

    /** The file as it is. */
    PLAIN,
    /**
     * The file with its last byte wrong. nucleus holds back the end of a file until it is verified, so a client never
     * gets this byte. One further ahead can reach a client, depending on timing, and npm may then report damaged data
     * instead of the cut-off.
     */
    CORRUPT,
    /** Half of the file, then the end of the connection, every time. */
    TRUNCATED,
    /** Like {@link #TRUNCATED} for the first request of a path, and like {@link #PLAIN} after it. */
    INTERRUPTED,
    /**
     * Like {@link #CORRUPT} for a file whose name starts with {@link UpstreamServer#SPOILED_PREFIX}, and like
     * {@link #PLAIN} for every other: one bad file among good ones.
     */
    SPOILED,
    /** Like {@link #PLAIN} for the first request of a path, and a 503 for every later one. */
    UNAVAILABLE,
    /** A redirect to the same file under {@link #PLAIN} on the host {@code files}. */
    MOVED,
    /** Like {@link #PLAIN} with a Bearer token for the image that is asked for, and else a 401 that asks for one. */
    CHALLENGED,
    /** Half of the file, then the rest once the test has released the path, or after a minute. */
    HELD,
    /**
     * For a file that begins like a JSON object: half of it for the first request of a path, and after that the file
     * with its first byte wrong. Each claims to be 64 KiB longer than the file, and ends early. What nucleus sends of
     * both can add up to the file for a client that takes up the first where it broke off.
     */
    SWITCHED;

    /** The first segment of the paths that are answered this way. */
    String segment() {
        return this.name().toLowerCase(Locale.ROOT);
    }
}
