package de.vptr.nucleus.app.repository;

import java.io.Closeable;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

import jakarta.annotation.PreDestroy;
import jakarta.ws.rs.core.HttpHeaders;

import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.fill.Adapter;
import de.vptr.nucleus.core.upstream.MirrorHealth;
import de.vptr.nucleus.core.upstream.Mirrors;

/**
 * The configured repositories of one format. They are set up during the start, which one that cannot be set up stops,
 * and closed when the application ends. A stop interrupts the running fills before that, see {@code StoreThreads}, and
 * a request of one that is left then fails as its client closes. Each format's subclass also answers the requests for
 * its files.
 *
 * @param <T>
 *            what stands for one repository
 */
public abstract class Repositories<T extends Adapter> {

    /** Makes what stands for one repository. */
    @FunctionalInterface
    protected interface Opener<T> {
        T open(Repository repository) throws GeneralSecurityException, IOException;
    }

    /** For a response whose representation the request's {@code Accept} chose. */
    protected static final Map<String, String> BY_ACCEPT = Map.of(HttpHeaders.VARY, HttpHeaders.ACCEPT);

    /** Answers the requests for the files. */
    protected final FillResponder responder;

    private final Map<String, T> byName;

    protected Repositories(final NucleusConfig config, final Format format, final Opener<T> opener,
            final FillResponder responder) {
        // Before super(): a failure here leaves no half-built object behind for a finalizer.
        this.byName = openAll(
                config.repositories().stream().filter(repository -> repository.format() == format).toList(), opener);
        this.responder = responder;
        super();
    }

    /** The repository of this name, which the configuration has in this format. */
    protected T get(final String name) {
        return Objects.requireNonNull(this.byName.get(name));
    }

    /** The health of each repository's mirrors, by the repository's name. */
    public Map<String, List<MirrorHealth>> health() {
        return this.each(Adapter::health);
    }

    /**
     * What each repository's content is cached under, by the repository's name, see {@link Adapter#upstream}. It is for
     * looking into the index and is never shown.
     */
    public Map<String, String> upstreams() {
        return this.each(Adapter::upstream);
    }

    private <V> Map<String, V> each(final Function<Adapter, V> value) {
        return this.byName.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, entry -> value.apply(entry.getValue())));
    }

    /** What these say of their repositories, by name. Each format has its own bean, and no two hold the same name. */
    public static <V> Map<String, V> merged(final List<Repositories<?>> formats,
            final Function<Repositories<?>, Map<String, V>> said) {
        return formats.stream().flatMap(format -> said.apply(format).entrySet().stream())
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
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
