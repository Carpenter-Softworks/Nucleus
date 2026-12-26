package de.vptr.nucleus.app;

import java.util.Map;
import java.util.Objects;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.maven.MavenRepositories;
import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.maven.MavenFile;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.ext.web.RoutingContext;

/**
 * Serves the content of the Maven repositories, which the {@code Host} header and the path name; other formats are not
 * served yet. A checksum file of Maven's metadata is answered with a checksum that is computed from the stored
 * metadata. A GET method, which Quarkus REST calls for HEAD too.
 */
@Path("")
public class RepositoryEndpoint {

    private final NucleusConfig config;
    private final AccessCheck access;
    private final MavenRepositories mavenRepositories;
    private final FillResponder responder;

    /** Serves the repositories of the configuration. */
    public RepositoryEndpoint(final NucleusConfig config, final AccessCheck access,
            final MavenRepositories mavenRepositories, final FillResponder responder) {
        this.config = config;
        this.access = access;
        this.mavenRepositories = mavenRepositories;
        this.responder = responder;
    }

    /**
     * Sends the file, or the checksum that it stands for, or an empty 404 if the request names none that nucleus
     * serves. A request that may not read the repository it names is refused before the file is looked at.
     */
    // The hyphen: no Java parameter can have this name, so Quarkus REST cannot fill one with the unchecked path.
    @GET
    @Path("{request-path:.*}")
    @RunOnVirtualThread
    public void get(@Context final HttpHeaders headers, @Context final RoutingContext context) {
        final var path = PathFilter.path(context);
        // Not host(), which would let a client with a made-up address choose whose share it uses.
        final var address = Objects.requireNonNullElse(context.request().remoteAddress().hostAddress(), "unknown");
        this.config.find(headers.getRequestHeader(HttpHeaders.HOST), path).ifPresentOrElse(
                repository -> this.access.check(context, headers, repository, address)
                        .ifPresent(grant -> this.send(context, grant, repository, path)),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }

    private void send(final RoutingContext context, final Grant grant, final Repository repository, final String path) {
        // A later format is added here.
        final var maven = this.mavenRepositories.find(repository.name());
        final var file = MavenFile.of(path.substring(repository.publicUrl().getRawPath().length()));
        if (maven.isPresent() && file.isPresent()) {
            final var resource = maven.get().resource(file.get());
            final var source = maven.get().source(file.get());
            file.get().computedChecksum().ifPresentOrElse(
                    algorithm -> this.responder.sendChecksum(context, grant, resource, source, algorithm),
                    () -> this.responder.send(context, grant, resource, source, Map.of()));
        } else {
            FillResponder.refuse(context, Status.NOT_FOUND);
        }
    }
}
