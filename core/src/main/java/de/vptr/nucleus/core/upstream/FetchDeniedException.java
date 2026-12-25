package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.Serial;

/** nucleus refused to fetch this URL, which is a security event. No other mirror is asked. */
public final class FetchDeniedException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    FetchDeniedException(final String message) {
        super(message);
    }
}
