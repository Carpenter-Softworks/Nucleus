package de.vptr.nucleus.app;

import java.io.Closeable;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.Map;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.upstream.Mirrors;

/** Sets up the configured repositories of one format. */
public final class OpenRepositories {

    /** Makes what stands for one repository. */
    @FunctionalInterface
    public interface Opener<T> {
        /** Sets up what stands for this repository. */
        T open(Repository repository) throws GeneralSecurityException, IOException;
    }

    private OpenRepositories() {
    }

    /**
     * Opens each configured repository of the format, by name. If one fails, those already open are closed.
     *
     * @throws IllegalStateException
     *             which names the repository that failed. It has no cause, since that could quote the configuration
     */
    // The cause is left out on purpose, see above.
    @SuppressWarnings("PMD.PreserveStackTrace")
    public static <T extends Closeable> Map<String, T> openAll(final NucleusConfig config, final Format format,
            final Opener<T> opener) {
        final var opened = new LinkedHashMap<String, T>();
        for (final var repository : config.repositories().stream().filter(candidate -> candidate.format() == format)
                .toList()) {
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
}
