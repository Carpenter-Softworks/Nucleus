package de.vptr.nucleus.core.upstream;

import java.io.IOException;

/** Hears of each connection refused over the server's certificate, for the log: the next mirror may hide it. */
@FunctionalInterface
public interface CertificateListener {

    /**
     * Called on the requesting thread, before the request fails.
     *
     * @param host
     *            {@code host:port}
     * @param cause
     *            the classes and reasons of the failure. It can quote names from the server's certificate
     */
    void rejected(String host, IOException cause);
}
