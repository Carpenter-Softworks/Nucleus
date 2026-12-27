package de.vptr.nucleus.core.config;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Keeps the paths under which clients ask an OCI registry free of other public URLs. */
final class RegistryPaths {

    private RegistryPaths() {
    }

    /**
     * Refuses a public URL below {@code /v2/} on a host with an OCI repository, since clients ask for the images there.
     *
     * @param nodes
     *            the repositories of the file by name, to report the problem at
     */
    static void check(final List<Repository> repositories, final Map<String, YamlNode> nodes) {
        final var registries = repositories.stream().filter(repository -> repository.format() == Format.OCI)
                .map(repository -> repository.publicUrl().getAuthority()).collect(Collectors.toSet());
        for (final var repository : repositories) {
            if (repository.publicUrl().getRawPath().startsWith("/v2/")
                    && registries.contains(repository.publicUrl().getAuthority())) {
                throw Objects.requireNonNull(nodes.get(repository.name())).get("publicUrl")
                        .error("must not begin with /v2/, where the OCI registry of this host is");
            }
        }
    }
}
