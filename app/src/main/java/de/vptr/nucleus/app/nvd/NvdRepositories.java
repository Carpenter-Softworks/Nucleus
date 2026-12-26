package de.vptr.nucleus.app.nvd;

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
import de.vptr.nucleus.core.nvd.FeedMeta;
import de.vptr.nucleus.core.nvd.NvdFile;
import de.vptr.nucleus.core.nvd.NvdRepository;
import de.vptr.nucleus.core.upstream.Mirrors;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/**
 * The configured repositories of the NVD format. They are set up during the start, which one that cannot be set up
 * stops, and closed when the application ends. Fills still running then fail.
 */
@Singleton
@Startup
public final class NvdRepositories {

    private final Map<String, NvdRepository> byName;
    private final FillResponder responder;

    NvdRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder) {
        this.byName = OpenRepositories.openAll(config, Format.NVD, repository -> new NvdRepository(repository,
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
        final var nvd = Objects.requireNonNull(this.byName.get(repository));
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

    @PreDestroy
    void close() throws IOException {
        Mirrors.closeAll(this.byName.values().iterator());
    }
}
