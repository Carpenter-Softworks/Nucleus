package de.vptr.nucleus.app.maven;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.OpenRepositories;
import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.maven.MavenFile;
import de.vptr.nucleus.core.maven.MavenRepository;
import de.vptr.nucleus.core.upstream.Mirrors;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/**
 * The configured repositories of the Maven format. They are set up during the start, which one that cannot be set up
 * stops, and closed when the application ends. Fills still running then fail.
 */
@Singleton
@Startup
public final class MavenRepositories {

    private final Map<String, MavenRepository> byName;
    private final FillResponder responder;

    MavenRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder) {
        this.byName = OpenRepositories.openAll(config, Format.MAVEN, repository -> new MavenRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
        this.responder = responder;
    }

    /**
     * Sends the file that the path names, or an empty 404 if it names none. This blocks until the response is over.
     *
     * @param grant
     *            that the request may read the repository
     * @param repository
     *            the name of a configured repository of the Maven format
     * @param path
     *            the part of the request path below the repository's {@code publicUrl}
     */
    public void send(final RoutingContext context, final Grant grant, final String repository, final String path) {
        final var maven = Objects.requireNonNull(this.byName.get(repository));
        MavenFile.of(path).ifPresentOrElse(
                file -> this.responder.send(context, grant, maven.resource(file), maven.source(file), Map.of()),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }

    @PreDestroy
    void close() throws IOException {
        Mirrors.closeAll(this.byName.values().iterator());
    }
}
