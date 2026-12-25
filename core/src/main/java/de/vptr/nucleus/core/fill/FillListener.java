package de.vptr.nucleus.core.fill;

import java.io.IOException;

import de.vptr.nucleus.core.store.ResourceKey;

/**
 * Hears of failed fills, for the log. A caller of {@link CacheFills} can also use it for a request that fails without a
 * failed fill, because the index or a stored file cannot be read.
 */
@FunctionalInterface
public interface FillListener {

    /**
     * Called once for each fill that failed, whether or not anyone was waiting for its content, after its requests were
     * told. It is not called for a fill that ended in {@link FillException.Reason#NOT_FOUND}, nor for one that was
     * given up because everyone left while it waited for a place, or while only its description was wanted. Also called
     * for each request whose content was evicted twice before it could be opened. It can be called from several threads
     * at once.
     *
     * @param cause
     *            what went wrong; a {@link FillException} if the {@link FillLimits} had no place for the fill, the
     *            store no room for its content, or the content was evicted twice. It may name the client, the upstream
     *            and digests
     */
    void failed(ResourceKey key, IOException cause);
}
