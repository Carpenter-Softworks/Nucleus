package de.vptr.nucleus.core.config;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import de.vptr.nucleus.core.digest.Digest;

/** The content of the configuration file. No repository serves content with one of the {@code deniedDigests}. */
public record NucleusConfig(List<Repository> repositories, Store store, Set<Digest> deniedDigests) {

    public NucleusConfig {
        repositories = List.copyOf(repositories);
        deniedDigests = Set.copyOf(deniedDigests);
    }

    /**
     * Whether a request with these {@code Host} header values names a repository's public host. The values are compared
     * as text and never parsed.
     */
    public boolean acceptsHost(final List<String> hostHeaders) {
        return hostHeaders.size() == 1 && this.repositories.stream().map(Repository::publicUrl)
                .flatMap(NucleusConfig::hostsOf).anyMatch(hostHeaders.getFirst().toLowerCase(Locale.ROOT)::equals);
    }

    private static Stream<String> hostsOf(final URI publicUrl) {
        final var host = publicUrl.getAuthority();
        return publicUrl.getPort() == -1 ? Stream.of(host, host + ":443") : Stream.of(host);
    }
}
