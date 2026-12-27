package de.vptr.nucleus.app.maven;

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
import de.vptr.nucleus.core.maven.MavenFile;
import de.vptr.nucleus.core.maven.MavenRepository;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/**
 * The configured repositories of the Maven format, see {@link Repositories}. It also answers the requests for their
 * files.
 */
@Singleton
@Startup
public final class MavenRepositories extends Repositories<MavenRepository> {

    private final FillResponder responder;

    MavenRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder) {
        super(config, Format.MAVEN, repository -> new MavenRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
        this.responder = responder;
    }

    /**
     * Sends the file that the path names, or an empty 404 if it names none. A checksum file of metadata is answered
     * with a checksum that is computed from the stored metadata. This blocks until the response is over.
     *
     * @param grant
     *            that the request may read the repository
     * @param repository
     *            the name of a configured repository of the Maven format
     * @param path
     *            the part of the request path below the repository's {@code publicUrl}
     */
    public void send(final RoutingContext context, final Grant grant, final String repository, final String path) {
        final var maven = this.get(repository);
        MavenFile.of(path).ifPresentOrElse(file -> {
            final var resource = maven.resource(file);
            final var source = maven.source(file);
            file.computedChecksum().ifPresentOrElse(
                    algorithm -> this.responder.sendChecksum(context, grant, resource, source, algorithm),
                    () -> this.responder.send(context, grant, resource, source, Map.of()));
        }, () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }
}
