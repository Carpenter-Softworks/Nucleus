package de.vptr.nucleus.app.fill;

import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

import de.vptr.nucleus.app.store.StoreThreads;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.store.BlobStore;

/**
 * Sets up the fills of the store, with the default limits and a virtual thread of {@link StoreThreads} for each fill.
 */
public class FillProducer {

    @Produces
    @Singleton
    FillLimits limits() {
        return FillLimits.defaults();
    }

    @Produces
    @Singleton
    FillLog log() {
        return new FillLog();
    }

    @Produces
    @Singleton
    FillResponder responder(final BlobStore store, final FillLimits limits, final FillLog log,
            final StoreThreads threads) {
        return new FillResponder(new CacheFills(store, limits, log, threads::execute), log);
    }
}
