package de.vptr.nucleus.core.digest;

import java.io.IOException;
import java.io.Serial;

/** Content was refused: its digests do not match, or do not reach the level or the record its resource requires. */
public final class UntrustedContentException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** Takes a message for the log, naming the digests involved. */
    public UntrustedContentException(final String message) {
        super(message);
    }
}
