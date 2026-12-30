package de.vptr.nucleus.core.digest;

import java.io.IOException;
import java.io.Serial;

/**
 * What an upstream sent with a 200 is not served, whatever the reason. The type lets a stale copy stand in (ADR-23), so
 * nothing else may throw it: no status, no refused URL, no token service, no interrupt. Its message can reach the log
 * and quotes nothing of the content.
 */
public class RefusedContentException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** Takes a message for the log. */
    public RefusedContentException(final String message) {
        super(message);
    }

    /** Takes a message for the log and what was found. */
    public RefusedContentException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
