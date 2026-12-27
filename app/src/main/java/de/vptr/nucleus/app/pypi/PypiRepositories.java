package de.vptr.nucleus.app.pypi;

import java.util.Map;

import jakarta.inject.Singleton;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.repository.Repositories;
import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.pypi.PypiFile;
import de.vptr.nucleus.core.pypi.PypiRepository;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/**
 * The configured repositories of the PyPI format, see {@link Repositories}. It also answers the requests for their
 * files.
 */
@Singleton
@Startup
public final class PypiRepositories extends Repositories<PypiRepository> {

    private final FillResponder responder;

    PypiRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder) {
        super(config, Format.PYPI, repository -> new PypiRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
        this.responder = responder;
    }

    /**
     * Sends the page, the file or the metadata of a file that the path names, or an empty 404 if it names none of them.
     * The representation of a page goes by {@code accept}. This blocks until the response is over.
     *
     * @param grant
     *            that the request may read the repository
     * @param repository
     *            the name of a configured repository of the PyPI format
     * @param path
     *            the part of the request path below the repository's {@code publicUrl}
     * @param accept
     *            as for {@link PypiFile#of}
     */
    public void send(final RoutingContext context, final Grant grant, final String repository, final String path,
            final String accept) {
        final var pypi = this.get(repository);
        PypiFile.of(path, accept).ifPresentOrElse(
                file -> this.responder.send(context, grant, pypi.resource(file), pypi.source(file),
                        file instanceof PypiFile.Page ? BY_ACCEPT : Map.of()),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }
}
