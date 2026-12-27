package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import jakarta.annotation.PreDestroy;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

import org.jboss.logging.Logger;

import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.Recovered;
import de.vptr.nucleus.core.store.StoreLimits;
import io.quarkus.runtime.Startup;

/**
 * Provides the configured store. It is opened during the start, after the database migration and before the port opens,
 * and a store that cannot be opened stops the start. A lock on its directory keeps a second nucleus out. It is freed
 * when the application ends, but only if no thread of {@link StoreThreads} is left, or else it goes with the process.
 */
@Singleton
public class StoreProducer {

    /** How much of the disk downloads leave free. */
    private static final long RESERVE = 1L << 30;

    private static final Logger LOG = Logger.getLogger(StoreProducer.class);

    // Every lock file that is open. One that a stop leaves to the process has nothing else that refers to it once this
    // bean is gone, and a garbage collection of the channel would free the lock.
    private static final Set<FileChannel> OPEN = ConcurrentHashMap.newKeySet();

    private final StoreThreads threads;
    private Optional<FileChannel> lockFile = Optional.empty();

    StoreProducer(final StoreThreads threads) {
        this.threads = threads;
    }

    @Produces
    @Singleton
    @Startup
    BlobStore store(final NucleusConfig config, final CacheIndex index) throws IOException {
        final var quotas = config.repositories().stream().filter(repository -> repository.quota().isPresent())
                .collect(Collectors.toMap(Repository::name, repository -> repository.quota().orElseThrow()));
        final var rules = new DenyRules(config.deniedDigests(),
                config.repositories().stream().collect(Collectors.toMap(Repository::name, Repository::deniedPaths)));
        final BlobStore store;
        try {
            this.lock(config.store().directory());
            store = BlobStore.open(config.store().directory(), index,
                    new StoreLimits(config.store().quota(), quotas, RESERVE), rules);
        } catch (final IOException | RuntimeException e) {
            this.release();
            throw e;
        }
        final var removed = store.recovered();
        if (!removed.equals(new Recovered(0, 0, 0))) {
            LOG.logf(removed.damaged() > 0 ? Logger.Level.WARN : Logger.Level.INFO,
                    "Opening the store removed %d temporary files, %d files that no entry referred to, and the entries"
                            + " of %d contents whose file was missing or of another size",
                    removed.temporary(), removed.unreferenced(), removed.damaged());
        }
        return store;
    }

    /** What the opening of the store removed, for those that may not use the {@link BlobStore} itself. */
    @Produces
    @Singleton
    Recovered recovered(final BlobStore store) {
        return store.recovered();
    }

    @PreDestroy
    void release() throws IOException {
        // Never waits: StoreThreads.end did, at a stop.
        if (this.lockFile.isPresent() && this.threads.shut()) {
            this.lockFile.get().close();
            OPEN.remove(this.lockFile.get());
        }
    }

    // On Linux, closing any channel of the lock file in this process frees the lock, so nothing else may open it. A new
    // IOException without the cause, since the cause quotes the path, which may be a secret written in the wrong place.
    @SuppressWarnings({ "PMD.PreserveStackTrace", "PMD.AvoidThrowingNewInstanceOfSameException" })
    private void lock(final Path directory) throws IOException {
        final FileLock lock;
        try {
            final var channel =
                    FileChannel.open(directory.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            this.lockFile = Optional.of(channel);
            OPEN.add(channel);
            lock = channel.tryLock();
        } catch (final IOException e) {
            throw new IOException("store.directory: must be an existing directory in which nucleus can create and lock "
                    + "a file (" + e.getClass().getSimpleName() + ")");
        }
        if (lock == null) {
            throw new IOException("Another nucleus uses the store directory. Stop it first: see "
                    + "\"One nucleus per store\" in docs/operations.md");
        }
    }
}
