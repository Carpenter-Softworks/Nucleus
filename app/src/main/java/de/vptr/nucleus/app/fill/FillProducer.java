package de.vptr.nucleus.app.fill;

import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

import de.vptr.nucleus.app.store.StoreThreads;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.store.BlobStore;

/**
 * Sets up the fills of the store, with the configuration's places for downloads and a virtual thread of
 * {@link StoreThreads} for each fill, and the one set of {@link ParsePlaces} that all formats share.
 */
public class FillProducer {

    @Produces
    @Singleton
    FillLimits limits(final NucleusConfig config) {
        return FillLimits.of(config.downloads());
    }

    @Produces
    @Singleton
    ParsePlaces places(final NucleusConfig config) {
        return new ParsePlaces(config.limits().lookUps());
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
