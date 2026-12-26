package de.vptr.nucleus.app.maven;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;

import de.vptr.nucleus.app.OpenRepositories;
import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.maven.MavenRepository;
import de.vptr.nucleus.core.upstream.Mirrors;
import io.quarkus.runtime.Startup;

/**
 * The configured repositories of the Maven format. They are set up during the start, which one that cannot be set up
 * stops, and closed when the application ends. Fills still running then fail.
 */
@Singleton
@Startup
public final class MavenRepositories {

    private final Map<String, MavenRepository> byName;

    MavenRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log) {
        this.byName = OpenRepositories.openAll(config, Format.MAVEN, repository -> new MavenRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
    }

    /** The repository of this name, empty if there is none of the Maven format. */
    public Optional<MavenRepository> find(final String name) {
        return Optional.ofNullable(this.byName.get(name));
    }

    @PreDestroy
    void close() throws IOException {
        Mirrors.closeAll(this.byName.values().iterator());
    }
}
