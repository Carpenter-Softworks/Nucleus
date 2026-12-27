package de.vptr.nucleus.app.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.stream.Collectors;

import jakarta.inject.Inject;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.app.maven.MavenRepositories;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.upstream.MirrorHealth;
import io.quarkus.test.junit.QuarkusTest;

/** Other tests ask the mirrors of the running application, so only their hosts are certain here. */
@QuarkusTest
class RepositoriesHealthTest {

    @Inject
    NucleusConfig config;

    @Inject
    MavenRepositories repositories;

    @Test
    void tellsTheHealthOfEveryRepositoryByName() {
        final var configured =
                this.config.repositories().stream().filter(repository -> repository.format() == Format.MAVEN)
                        .collect(Collectors.toMap(Repository::name, repository -> repository.upstreams().stream()
                                .map(upstream -> upstream.url().getRawAuthority()).toList()));

        assertEquals(configured, this.repositories.health().entrySet().stream().collect(Collectors
                .toMap(Map.Entry::getKey, entry -> entry.getValue().stream().map(MirrorHealth::host).toList())));
    }
}
