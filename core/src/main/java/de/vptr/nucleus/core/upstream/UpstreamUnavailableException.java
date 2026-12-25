package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.Serial;

/**
 * The next mirror may be asked, for one of the reasons in ADR-16 and ADR-21. If there is none, a stored copy may stand
 * in for the content (ADR-23).
 */
public final class UpstreamUnavailableException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** With a message that names no more than the host and the kind of failure. */
    public UpstreamUnavailableException(final String message) {
        super(message);
    }
}
