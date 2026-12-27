package de.vptr.nucleus.app.npm;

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
import de.vptr.nucleus.core.npm.NpmFile;
import de.vptr.nucleus.core.npm.NpmRepository;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/**
 * The configured repositories of the npm format, see {@link Repositories}. It also answers the requests for their
 * files.
 */
@Singleton
@Startup
public final class NpmRepositories extends Repositories<NpmRepository> {

    private final FillResponder responder;

    NpmRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder) {
        super(config, Format.NPM, repository -> new NpmRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
        this.responder = responder;
    }

    /**
     * Sends the document or the tarball that the path names, or an empty 404 if it names neither. The representation of
     * a document goes by {@code accept}. This blocks until the response is over.
     *
     * @param grant
     *            that the request may read the repository
     * @param repository
     *            the name of a configured repository of the npm format
     * @param path
     *            the part of the request path below the repository's {@code publicUrl}
     * @param accept
     *            as for {@link NpmFile#of}
     */
    public void send(final RoutingContext context, final Grant grant, final String repository, final String path,
            final String accept) {
        final var npm = this.get(repository);
        NpmFile.of(path, accept).ifPresentOrElse(
                file -> this.responder.send(context, grant, npm.resource(file), npm.source(file),
                        file instanceof NpmFile.Metadata ? BY_ACCEPT : Map.of()),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }
}
