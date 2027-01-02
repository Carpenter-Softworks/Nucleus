package de.vptr.nucleus.core.config;

import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import de.vptr.nucleus.core.digest.Digest;

/**
 * The content of the configuration file. The {@code deniedDigests} are for all repositories. Without {@code ui} there
 * is no web UI.
 */
public record NucleusConfig(List<Repository> repositories, List<AccessToken> tokens, Store store, Downloads downloads,
        Limits limits, Set<Digest> deniedDigests, Optional<Ui> ui) {

    /** Copies the collections, so that nobody can change them later. */
    public NucleusConfig {
        repositories = List.copyOf(repositories);
        tokens = List.copyOf(tokens);
        deniedDigests = Set.copyOf(deniedDigests);
    }

    /**
     * Whether a request with these {@code Host} header values names a repository's public host or the UI's. The values
     * are compared as text and never parsed.
     */
    public boolean acceptsHost(final List<String> hostHeaders) {
        return this.isUi(hostHeaders)
                || this.repositories.stream().anyMatch(repository -> names(hostHeaders, repository.publicUrl()));
    }

    /** Whether a request with these {@code Host} header values is for the UI, as in {@link #acceptsHost}. */
    public boolean isUi(final List<String> hostHeaders) {
        return this.ui.filter(found -> names(hostHeaders, found.url())).isPresent();
    }

    /**
     * The repository that a request is for: its host is the one {@code Host} value, as in {@link #acceptsHost}, and
     * {@code path} begins with its {@link Repository#requestPath}. Of nested repositories the innermost wins.
     *
     * @param path
     *            the path in the form {@code RequestPath.canonical} gives
     */
    public Optional<Repository> find(final List<String> hostHeaders, final String path) {
        return this.repositories.stream().filter(
                repository -> names(hostHeaders, repository.publicUrl()) && path.startsWith(repository.requestPath()))
                .max(Comparator.comparingInt(repository -> repository.requestPath().length()));
    }

    /** The repositories of the format {@code oci} whose host is the one {@code Host} value, as in {@link #find}. */
    public List<Repository> ociOn(final List<String> hostHeaders) {
        return this.repositories.stream()
                .filter(repository -> repository.format() == Format.OCI && names(hostHeaders, repository.publicUrl()))
                .toList();
    }

    /**
     * The most bytes that one file of the repository may have. It is so small that {@link Downloads#perUpstream}
     * downloads of that size, and one file more, fit into the store's quota and into the repository's own.
     */
    public long largestFile(final Repository repository) {
        return Math.min(this.store.quota(), repository.quota().orElse(Long.MAX_VALUE))
                / (this.downloads.perUpstream() + 1L);
    }

    private static boolean names(final List<String> hostHeaders, final URI url) {
        return hostHeaders.size() == 1
                && hostsOf(url).anyMatch(hostHeaders.getFirst().toLowerCase(Locale.ROOT)::equals);
    }

    private static Stream<String> hostsOf(final URI url) {
        final var host = url.getAuthority();
        return url.getPort() == -1 ? Stream.of(host, host + ":443") : Stream.of(host);
    }
}
