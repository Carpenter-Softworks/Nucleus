package de.vptr.nucleus.app.p2;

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
import de.vptr.nucleus.core.p2.P2File;
import de.vptr.nucleus.core.p2.P2Repository;
import de.vptr.nucleus.core.store.Resource;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/**
 * The configured repositories of the p2 format, see {@link Repositories}. It also answers the requests for their files,
 * since the checksums of an artifact are found in the document of its directory.
 */
@Singleton
@Startup
public final class P2Repositories extends Repositories<P2Repository> {

    private final FillResponder responder;

    P2Repositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder) {
        super(config, Format.P2, repository -> new P2Repository(repository, config.repositories(),
                config.largestFile(repository, limits.fillsPerUpstream()), log, log, limits.fillDuration()));
        this.responder = responder;
    }

    /**
     * Sends the index, the document or the artifact that the path names, or an empty 404 if it names none of them. An
     * artifact that is not stored is looked up in the artifacts document of its directory, which is read through the
     * cache first, and one that the document does not list is a 404. This blocks until the response is over.
     *
     * @param grant
     *            that the request may read the repository
     * @param repository
     *            the name of a configured repository of the p2 format
     * @param path
     *            the part of the request path below the repository's {@code publicUrl}
     */
    public void send(final RoutingContext context, final Grant grant, final String repository, final String path) {
        final var p2 = this.get(repository);
        P2File.of(path).ifPresentOrElse(file -> this.send(context, grant, p2, file),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }

    private void send(final RoutingContext context, final Grant grant, final P2Repository p2, final P2File file) {
        final var resource = p2.resource(file);
        switch (file) {
            case final P2File.Index index -> this.responder.send(context, grant, resource, p2.source(index), Map.of());
            case final P2File.Metadata metadata ->
                this.responder.send(context, grant, resource, p2.source(metadata), Map.of());
            case final P2File.Artifact artifact -> this.send(context, grant, p2, artifact, resource);
        }
    }

    /** A stored artifact needs no document, which may be gone by now. */
    private void send(final RoutingContext context, final Grant grant, final P2Repository p2,
            final P2File.Artifact artifact, final Resource resource) {
        if (this.responder.sendStored(context, grant, resource, Map.of())) {
            return;
        }
        final var listing = artifact.listing();
        this.responder
                .read(context, grant, p2.resource(listing), p2.source(listing), content -> p2.listed(artifact, content))
                .ifPresent(found -> found.ifPresentOrElse(
                        listed -> this.responder.send(context, grant, resource, p2.source(artifact, listed), Map.of()),
                        () -> FillResponder.refuse(context, Status.NOT_FOUND)));
    }
}
