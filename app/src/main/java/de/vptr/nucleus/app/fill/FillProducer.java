package de.vptr.nucleus.app.fill;

import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.store.BlobStore;

/** Sets up the fills of the store, with the default limits and a virtual thread for each fill. */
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
    FillResponder responder(final BlobStore store, final FillLimits limits, final FillLog log) {
        return new FillResponder(new CacheFills(store, limits, log, Thread::startVirtualThread), log);
    }
}
