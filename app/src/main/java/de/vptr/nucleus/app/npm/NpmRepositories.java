package de.vptr.nucleus.app.npm;

import jakarta.inject.Singleton;

import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.app.repository.Repositories;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.npm.NpmRepository;
import io.quarkus.runtime.Startup;

/** The configured repositories of the npm format, see {@link Repositories}. */
@Singleton
@Startup
public final class NpmRepositories extends Repositories<NpmRepository> {

    NpmRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log) {
        super(config, Format.NPM, repository -> new NpmRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
    }
}
