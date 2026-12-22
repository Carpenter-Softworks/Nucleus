package de.vptr.nucleus.core.fill;

import java.io.IOException;

import de.vptr.nucleus.core.store.ResourceKey;

/** Hears of failed fills, for the log. */
@FunctionalInterface
public interface FillListener {

    /**
     * Called once for each fill that failed, whether or not anyone was waiting for its content, after its requests were
     * told. It can be called from several threads at once.
     *
     * @param cause
     *            what went wrong; a {@link FillException} if the fill was refused by the {@link FillLimits}. It may
     *            name the client, the upstream and digests
     */
    void failed(ResourceKey key, IOException cause);
}
