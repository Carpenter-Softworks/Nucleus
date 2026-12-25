package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.Serial;

/**
 * A body broke off, stalled or took too long. The upstream did answer, so no other mirror is asked (ADR-21), unlike
 * after an {@link UpstreamUnavailableException}. A stored copy may stand in for the content (ADR-23).
 */
public final class BrokenBodyException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** With a message that names no more than the host and the kind of failure. */
    public BrokenBodyException(final String message) {
        super(message);
    }
}
