package de.vptr.nucleus.core.upstream;

import java.io.IOException;

/**
 * Hears of each address and each certificate that nucleus refused to use, for the log: that the next mirror is asked
 * may hide it.
 */
@FunctionalInterface
public interface RefusalListener {

    /**
     * Called on the requesting thread, before anything else is tried.
     *
     * @param host
     *            {@code host:port}
     * @param cause
     *            the failure. Its messages and those of its causes can quote names from the server's certificate
     */
    void refused(String host, IOException cause);
}
