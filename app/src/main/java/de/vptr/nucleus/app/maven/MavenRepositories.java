package de.vptr.nucleus.app.maven;

import jakarta.inject.Singleton;

import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.app.repository.Repositories;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.maven.MavenRepository;
import io.quarkus.runtime.Startup;

/** The configured repositories of the Maven format, see {@link Repositories}. */
@Singleton
@Startup
public final class MavenRepositories extends Repositories<MavenRepository> {

    MavenRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log) {
        super(config, Format.MAVEN, repository -> new MavenRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
    }
}
