package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.io.Serial;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.store.DeniedException;

/** A request got no content, or not all of it. */
public final class FillException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final Reason reason;
    private final boolean atFallback;

    /** Refuses a request because there is no place for it, its reader or its fill: {@link Reason#BUSY}. */
    FillException(final String message) {
        this(Reason.BUSY, message);
    }

    private FillException(final Reason reason, final String message) {
        this(reason, message, false);
    }

    private FillException(final Reason reason, final String message, final boolean atFallback) {
        super(message);
        this.reason = reason;
        this.atFallback = atFallback;
    }

    /**
     * With what caused it: a store without room, a deny rule, or the failure of a shared fill, passed on to one of its
     * requests.
     */
    FillException(final Reason reason, final String message, final Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.atFallback = false;
    }

    /**
     * For {@link ContentSource#fetch} to throw, never for the body, when the first mirror answers that the content does
     * not exist, with 404 or 410: {@link Reason#NOT_FOUND}, which does not tell the two apart. It is remembered for a
     * minute, in which nobody asks the upstream again. If nothing is stored, that is an ordinary answer, of which no
     * {@link FillListener} hears. For content that is stored it means that it was removed, and the resource's
     * {@link Freshness#keepRemoved} says what becomes of the copy (ADR-23).
     */
    public static FillException notFound(final String message) {
        return new FillException(Reason.NOT_FOUND, message);
    }

    /**
     * As {@link #notFound}, for an answer that does not say that the content was removed, or that it will not be there
     * for another request: that of a later mirror, or of one path of content that the upstream also has at another, as
     * an apt index by name and by hash. A stale copy stands in, and without one nothing is remembered.
     */
    public static FillException notFoundAtFallback(final String message) {
        return new FillException(Reason.NOT_FOUND, message, true);
    }

    /** For what the store refuses because of a deny rule. */
    static FillException denied(final DeniedException refusal) {
        return new FillException(Reason.DENIED, "A deny rule names the resource or its content", refusal);
    }

    /** Tells a refusal, and content that does not exist, from a failure. */
    public Reason reason() {
        return this.reason;
    }

    /** Whether this came from {@link #notFoundAtFallback}. */
    boolean atFallback() {
        return this.atFallback;
    }

    /** Why there is no content. */
    public enum Reason {
        /**
         * The {@link FillLimits} have no place for the request, its reader or its fill, or the store has no room for
         * the content now, or evicted it before it could be opened (twice, where a second fill was possible); the same
         * request can succeed later.
         */
        BUSY,
        /** The upstream says that there is no such content. */
        NOT_FOUND,
        /** A deny rule names the resource's path or its content (ADR-24). */
        DENIED,
        /**
         * The fill went wrong, as the cause says, which includes reaching its duration or its unwatched bytes, and
         * content that is larger than a limit of the store.
         */
        FAILED
    }
}
