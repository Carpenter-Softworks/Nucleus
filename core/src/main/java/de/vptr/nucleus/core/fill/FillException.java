package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.io.Serial;

/** A request got no content, or not all of it. */
public final class FillException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final Reason reason;

    /** Refuses a request because there is no place for it, its reader or its fill: {@link Reason#BUSY}. */
    FillException(final String message) {
        this(Reason.BUSY, message);
    }

    private FillException(final Reason reason, final String message) {
        super(message);
        this.reason = reason;
    }

    /** With what caused it: a store without room, or the failure of a shared fill, passed on to one of its requests. */
    FillException(final Reason reason, final String message, final Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /**
     * For a {@link ContentSource} to throw when the upstream answers that the content does not exist, with 404 or 410:
     * {@link Reason#NOT_FOUND}, which does not tell the two apart. That is an ordinary answer, so no
     * {@link FillListener} hears of such a fill. Nothing is cached, so the next request fetches again.
     */
    public static FillException notFound(final String message) {
        return new FillException(Reason.NOT_FOUND, message);
    }

    /** Tells a refusal, and content that does not exist, from a failure. */
    public Reason reason() {
        return this.reason;
    }

    /** Why there is no content. */
    public enum Reason {
        /**
         * The {@link FillLimits} have no place for the request, its reader or its fill, or the store has no room for
         * the content now; the same request can succeed later.
         */
        BUSY,
        /** The upstream says that there is no such content. */
        NOT_FOUND,
        /**
         * The fill went wrong, as the cause says, which includes reaching its duration or its unwatched bytes, and
         * content that is larger than a limit of the store.
         */
        FAILED
    }
}
