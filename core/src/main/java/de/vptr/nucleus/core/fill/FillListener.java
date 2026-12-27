package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.time.Instant;

import de.vptr.nucleus.core.store.DeniedException;
import de.vptr.nucleus.core.store.ResourceKey;

/**
 * Hears of failed fills, of failed refreshes, of content that is gone and of content that a later mirror sent, for the
 * log. A caller of {@link CacheFills} can also use it for a request that fails without a failed fill, because the index
 * or a stored file cannot be read, or because an adapter cannot use what a stored document says.
 */
@FunctionalInterface
public interface FillListener {

    /**
     * Called once for each fill that failed, whether or not anyone was waiting for its content, after its requests were
     * told. It is not called for a fill that ended in {@link FillException.Reason#NOT_FOUND}, nor for one that was
     * given up because everyone left while it waited for a place, or while only its description was wanted. Also called
     * for each request that was refused because its content was evicted before it could be opened, and for each that a
     * deny rule refused when it looked for stored content. It can be called from several threads at once.
     *
     * @param cause
     *            what went wrong; a {@link FillException} if the {@link FillLimits} had no place for the fill, the
     *            store no room for its content, the content was evicted, or a deny rule refused it, with a
     *            {@link DeniedException} as its cause. It may name the client, the upstream, digests and denied paths
     */
    void failed(ResourceKey key, IOException cause);

    /**
     * Called once for each refresh that failed and ended in the stored copy, before the requests are told, and for one
     * that found no place until its requests had taken the copy. It is not called for a copy that is served because
     * refreshes pause. Unless overridden, this counts as a failure.
     *
     * @param fetchedAt
     *            when the copy that stands in was fetched
     * @param cause
     *            what went wrong, as for {@link #failed}
     */
    default void stale(final ResourceKey key, final Instant fetchedAt, final IOException cause) {
        this.failed(key, cause);
    }

    /**
     * Called once for each refresh in which the first mirror said that stored content is gone, before the requests are
     * told. Unless overridden, this counts as a failure.
     *
     * @param kept
     *            whether the copy is kept, and served unless a deny rule names it; otherwise its index entry is removed
     * @param cause
     *            the upstream's answer
     */
    default void gone(final ResourceKey key, final boolean kept, final IOException cause) {
        this.failed(key, cause);
    }

    /**
     * Called once after content was published whose response named a later mirror, before the requests are told; not
     * for content that was refused. Unless overridden, this does nothing.
     *
     * @param host
     *            the mirror's host, as the response named it
     */
    default void fromLaterMirror(final ResourceKey key, final String host) {
    }
}
