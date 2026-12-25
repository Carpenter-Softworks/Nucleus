package de.vptr.nucleus.app;

import java.util.Map;
import java.util.Objects;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;

import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.maven.MavenRepositories;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.maven.MavenFile;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.ext.web.RoutingContext;

/**
 * Serves the content of the Maven repositories, which the {@code Host} header and the path name; other formats are not
 * served yet. A GET method, which Quarkus REST calls for HEAD too.
 */
@Path("")
public class RepositoryEndpoint {

    private final NucleusConfig config;
    private final MavenRepositories mavenRepositories;
    private final FillResponder responder;

    /** Serves the repositories of the configuration. */
    public RepositoryEndpoint(final NucleusConfig config, final MavenRepositories mavenRepositories,
            final FillResponder responder) {
        this.config = config;
        this.mavenRepositories = mavenRepositories;
        this.responder = responder;
    }

    /** Sends the file, or an empty 404 if the request names none that nucleus serves. */
    // The hyphen: no Java parameter can have this name, so Quarkus REST cannot fill one with the unchecked path.
    @GET
    @Path("{request-path:.*}")
    @RunOnVirtualThread
    public void get(@Context final HttpHeaders headers, @Context final RoutingContext context) {
        final var path = PathFilter.path(context);
        final var found = this.config.find(headers.getRequestHeader(HttpHeaders.HOST), path);
        // A later format is added here.
        final var maven = found.flatMap(repository -> this.mavenRepositories.find(repository.name()));
        final var file =
                found.flatMap(repository -> MavenFile.of(path.substring(repository.publicUrl().getRawPath().length())));
        if (maven.isPresent() && file.isPresent()) {
            // Not host(), which would let a client with a made-up address choose whose share it uses.
            final var client = Objects.requireNonNullElse(context.request().remoteAddress().hostAddress(), "unknown");
            this.responder.send(context, maven.get().resource(file.get()), client, maven.get().source(file.get()),
                    Map.of());
        } else {
            FillResponder.notFound(context);
        }
    }
}
