package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.Serial;

/** The next mirror may be asked, for one of the reasons in ADR-16 and ADR-21. */
public final class UpstreamUnavailableException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    UpstreamUnavailableException(final String message) {
        super(message);
    }
}
