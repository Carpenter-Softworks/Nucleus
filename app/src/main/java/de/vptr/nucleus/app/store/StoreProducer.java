package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.util.stream.Collectors;

import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

import org.jboss.logging.Logger;

import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.Recovered;
import de.vptr.nucleus.core.store.StoreLimits;
import io.quarkus.runtime.Startup;

/**
 * Provides the configured store. It is opened during the start, after the database migration and before the port opens,
 * and a store that cannot be opened stops the start.
 */
public class StoreProducer {

    /** How much of the disk downloads leave free. */
    private static final long RESERVE = 1L << 30;

    private static final Logger LOG = Logger.getLogger(StoreProducer.class);

    @Produces
    @Singleton
    @Startup
    BlobStore store(final NucleusConfig config, final CacheIndex index) throws IOException {
        final var quotas = config.repositories().stream().filter(repository -> repository.quota().isPresent())
                .collect(Collectors.toMap(Repository::name, repository -> repository.quota().orElseThrow()));
        final var store = BlobStore.open(config.store().directory(), index,
                new StoreLimits(config.store().quota(), quotas, RESERVE));
        final var removed = store.recovered();
        if (!removed.equals(new Recovered(0, 0, 0))) {
            LOG.logf(removed.damaged() > 0 ? Logger.Level.WARN : Logger.Level.INFO,
                    "Opening the store removed %d temporary files, %d files that no entry referred to, and the entries"
                            + " of %d contents whose file was missing or of another size",
                    removed.temporary(), removed.unreferenced(), removed.damaged());
        }
        return store;
    }
}
