package de.vptr.nucleus.app.pypi;

import jakarta.inject.Singleton;

import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.app.repository.Repositories;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.pypi.PypiRepository;
import io.quarkus.runtime.Startup;

/** The configured repositories of the PyPI format, see {@link Repositories}. */
@Singleton
@Startup
public final class PypiRepositories extends Repositories<PypiRepository> {

    PypiRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log) {
        super(config, Format.PYPI, repository -> new PypiRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
    }
}
