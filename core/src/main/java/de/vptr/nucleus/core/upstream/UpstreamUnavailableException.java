package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.Serial;

/** The upstream gave no answer, or one that says to try later: the next mirror may be asked (ADR-16). */
public final class UpstreamUnavailableException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    UpstreamUnavailableException(final String message) {
        super(message);
    }
}
