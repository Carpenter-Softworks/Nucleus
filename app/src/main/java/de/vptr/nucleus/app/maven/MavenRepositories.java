package de.vptr.nucleus.app.maven;

import java.io.Closeable;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;

import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.maven.MavenRepository;
import de.vptr.nucleus.core.upstream.Mirrors;
import io.quarkus.runtime.Startup;

/**
 * The configured repositories of the Maven format. They are set up during the start, which one that cannot be set up
 * stops, and closed when the application ends. A stop interrupts the running fills before that, see
 * {@code StoreThreads}, and a request of one that is left then fails as its client closes.
 */
@Singleton
@Startup
public final class MavenRepositories {

    /** Makes what stands for one repository. */
    @FunctionalInterface
    interface Opener<T> {
        T open(Repository repository) throws GeneralSecurityException, IOException;
    }

    private final Map<String, MavenRepository> byName;

    MavenRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log) {
        this.byName = openAll(
                config.repositories().stream().filter(repository -> repository.format() == Format.MAVEN).toList(),
                repository -> new MavenRepository(repository, config.largestFile(repository, limits.fillsPerUpstream()),
                        log, limits.fillDuration()));
    }

    /** The repository of this name, empty if there is none of the Maven format. */
    public Optional<MavenRepository> find(final String name) {
        return Optional.ofNullable(this.byName.get(name));
    }

    /**
     * Opens each repository, by name. If one fails, those already open are closed.
     *
     * @throws IllegalStateException
     *             which names the repository that failed. It has no cause, since that could quote the configuration
     */
    // The cause is left out on purpose, see above.
    @SuppressWarnings("PMD.PreserveStackTrace")
    static <T extends Closeable> Map<String, T> openAll(final List<Repository> repositories, final Opener<T> opener) {
        final var opened = new LinkedHashMap<String, T>();
        for (final var repository : repositories) {
            try {
                opened.put(repository.name(), opener.open(repository));
            } catch (final GeneralSecurityException | IOException | RuntimeException e) {
                final var failure = new IllegalStateException("Repository \"" + repository.name()
                        + "\" cannot be set up (" + e.getClass().getSimpleName() + ")");
                try {
                    Mirrors.closeAll(opened.values().iterator());
                } catch (final IOException closing) {
                    failure.addSuppressed(closing);
                }
                throw failure;
            }
        }
        return opened;
    }

    @PreDestroy
    void close() throws IOException {
        Mirrors.closeAll(this.byName.values().iterator());
    }
}
