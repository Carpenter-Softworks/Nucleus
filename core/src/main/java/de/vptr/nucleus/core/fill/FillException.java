package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.io.Serial;

/** A request got no content, or not all of it. */
public final class FillException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final Reason reason;

    /** Refuses a request because a limit is reached: {@link Reason#BUSY}. */
    FillException(final String message) {
        super(message);
        this.reason = Reason.BUSY;
    }

    /** Passes the failure of a shared fill on to one of its requests. */
    FillException(final Reason reason, final String message, final Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /** Tells a refusal from a failure. */
    public Reason reason() {
        return this.reason;
    }

    /** Why there is no content. */
    public enum Reason {
        /** One of the {@link FillLimits} is reached; the same request can succeed later. */
        BUSY,
        /** The fill went wrong, as the cause says. */
        FAILED
    }
}
