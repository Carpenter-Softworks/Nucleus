package de.vptr.nucleus.app.apt;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

import jakarta.inject.Singleton;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.repository.Repositories;
import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.apt.AptFile;
import de.vptr.nucleus.core.apt.AptRepository;
import de.vptr.nucleus.core.apt.SuiteRelease;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.store.ListedDigests;
import de.vptr.nucleus.core.store.ResourceKey;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/** The configured repositories of the apt format, see {@link Repositories}. */
@Singleton
@Startup
public final class AptRepositories extends Repositories<AptRepository> {

    private final ListedDigests digests;
    private final FillLog log;

    AptRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder, final ListedDigests digests, final ParsePlaces places) {
        super(config, Format.APT, repository -> new AptRepository(repository, config.largestFile(repository), log,
                limits.fillDuration(), places), responder);
        this.digests = digests;
        this.log = log;
    }

    /**
     * Sends the {@code InRelease}, the index or the package that the path names, or an empty 404 if it names none of
     * them. An index by its name is looked up in the {@code InRelease} of its suite, which is read through the cache
     * first, and one that it does not list is a 404. The packages of a {@code Packages} are put on record before it is
     * sent; an index that may be one and is in a form that is not read is a 404 too. This blocks until the response is
     * over.
     *
     * @param grant
     *            that the request may read the repository
     * @param repository
     *            the name of a configured repository of the apt format
     * @param path
     *            the part of the request path below the repository's {@code publicUrl}
     */
    public void send(final RoutingContext context, final Grant grant, final String repository, final String path) {
        final var apt = this.get(repository);
        AptFile.of(path).ifPresentOrElse(file -> this.send(context, grant, apt, file),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }

    private void send(final RoutingContext context, final Grant grant, final AptRepository apt, final AptFile file) {
        switch (file) {
            case final AptFile.Release release ->
                this.responder.send(context, grant, apt.resource(release), apt.source(release), Map.of());
            case final AptFile.HashedIndex index ->
                this.index(context, grant, apt, index, apt.source(index), index.mayListPackages());
            case final AptFile.NamedIndex index -> this.named(context, grant, apt, index);
            case final AptFile.Deb deb -> this.deb(context, grant, apt, deb);
        }
    }

    private void named(final RoutingContext context, final Grant grant, final AptRepository apt,
            final AptFile.NamedIndex index) {
        final var release = index.release();
        this.responder
                .read(context, grant, apt.resource(release), apt.source(release),
                        content -> SuiteRelease.find(content, index.name()))
                .ifPresent(found -> found.ifPresentOrElse(
                        listed -> this.index(context, grant, apt, index.hashed(listed.digest()),
                                apt.source(index, listed), index.listsPackages()),
                        () -> FillResponder.refuse(context, Status.NOT_FOUND)));
    }

    /** Sends an index, which is cached by its hash however it was asked for. */
    private void index(final RoutingContext context, final Grant grant, final AptRepository apt,
            final AptFile.HashedIndex index, final ContentSource source, final boolean listsPackages) {
        if (!listsPackages || this.recorded(context, grant, apt, index, source)) {
            this.responder.send(context, grant, apt.resource(index), source, Map.of());
        }
    }

    /**
     * Sees that the packages of the index are on record, which they are once. A client that has the index asks for them
     * next. False if the request has been answered.
     */
    private boolean recorded(final RoutingContext context, final Grant grant, final AptRepository apt,
            final AptFile.HashedIndex index, final ContentSource source) {
        final var resource = apt.resource(index);
        try {
            // A short cut, so that an index on record is not opened.
            if (this.digests.isRecorded(resource.key())) {
                return true;
            }
        } catch (final IOException e) {
            this.failed(context, resource.key(), e);
            return false;
        }
        final var read = this.responder.read(context, grant, resource, source,
                content -> apt.record(index, content, this.digests));
        read.filter(recorded -> !recorded).ifPresent(_ -> FillResponder.refuse(context, Status.NOT_FOUND));
        return read.orElse(false);
    }

    /** A stored package that was checked needs no record, which may be gone by now. */
    private void deb(final RoutingContext context, final Grant grant, final AptRepository apt, final AptFile.Deb deb) {
        final var checked = apt.resource(deb);
        if (this.responder.sendStored(context, grant, checked, Map.of())) {
            return;
        }
        // What lists gave for it, or else its first use, so that the bytes stay without the lists too.
        final Set<Digest> found;
        try {
            found = this.digests.find(checked.key());
        } catch (final IOException e) {
            this.failed(context, checked.key(), e);
            return;
        }
        this.responder.send(context, grant, found.isEmpty() ? apt.unverified(deb) : checked, apt.source(deb, found),
                Map.of());
    }

    /** The digests on record cannot be read or written. */
    private void failed(final RoutingContext context, final ResourceKey key, final IOException cause) {
        this.log.failed(key, cause);
        FillResponder.refuse(context, Status.BAD_GATEWAY);
    }
}
