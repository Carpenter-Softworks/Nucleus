package de.vptr.nucleus.e2e;

import java.util.Locale;

/**
 * How the upstream answers, chosen by the first segment of a request's path. It runs in the upstream's container, which
 * has nothing but the JDK.
 */
enum Behaviour {

    PLAIN, CORRUPT, TRUNCATED, INTERRUPTED, MOVED;

    /** The first segment of the paths that are answered this way. */
    String segment() {
        return this.name().toLowerCase(Locale.ROOT);
    }
}
