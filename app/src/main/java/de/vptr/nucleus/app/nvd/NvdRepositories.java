package de.vptr.nucleus.app.nvd;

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
import de.vptr.nucleus.core.nvd.FeedMeta;
import de.vptr.nucleus.core.nvd.NvdFile;
import de.vptr.nucleus.core.nvd.NvdRepository;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/**
 * The configured repositories of the NVD format, see {@link Repositories}. It also answers the requests for their
 * files, since a feed is found through its {@code .meta}.
 */
@Singleton
@Startup
public final class NvdRepositories extends Repositories<NvdRepository> {

    private final FillResponder responder;

    NvdRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder) {
        super(config, Format.NVD, repository -> new NvdRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
        this.responder = responder;
    }

    /**
     * Sends the {@code .meta} or the feed that the path names, or an empty 404 if it names neither. A feed is the one
     * of the date in the {@code .meta}, which is read through the cache first. This blocks until the response is over.
     *
     * @param grant
     *            that the request may read the repository
     * @param repository
     *            the name of a configured repository of the NVD format
     * @param path
     *            the part of the request path below the repository's {@code publicUrl}
     */
    public void send(final RoutingContext context, final Grant grant, final String repository, final String path) {
        final var nvd = this.get(repository);
        NvdFile.of(path).ifPresentOrElse(file -> this.send(context, grant, nvd, file),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }

    private void send(final RoutingContext context, final Grant grant, final NvdRepository nvd, final NvdFile file) {
        if (file.isMeta()) {
            this.responder.send(context, grant, nvd.meta(file), nvd.metaSource(file), Map.of());
            return;
        }
        this.responder.read(context, grant, nvd.meta(file), nvd.metaSource(file)).ifPresent(meta -> {
            // The source of a .meta refuses one that does not parse, so none is stored.
            final var asked = FeedMeta.parse(meta).orElseThrow();
            this.responder.send(context, grant, nvd.feed(file, asked), nvd.feedSource(file, asked), Map.of());
        });
    }
}
