package de.vptr.nucleus.app.oci;

import java.util.Map;
import java.util.Optional;

import jakarta.inject.Singleton;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.Dialect;
import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.repository.Repositories;
import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.oci.OciError;
import de.vptr.nucleus.core.oci.OciFile;
import de.vptr.nucleus.core.oci.OciRepository;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;

/**
 * The configured repositories of the OCI format, see {@link Repositories}. It also answers the requests for their
 * files, since a registry's answers have header fields and error documents of their own.
 */
@Singleton
@Startup
public final class OciRepositories extends Repositories<OciRepository> {

    private final FillResponder responder;

    OciRepositories(final NucleusConfig config, final FillLimits limits, final FillLog log,
            final FillResponder responder) {
        super(config, Format.OCI, repository -> new OciRepository(repository,
                config.largestFile(repository, limits.fillsPerUpstream()), log, limits.fillDuration()));
        this.responder = responder;
    }

    /**
     * Sends the blob that the path names, or a 404 that says so if it names none. This blocks until the response is
     * over.
     *
     * @param grant
     *            that the request may read the repository
     * @param repository
     *            the name of a configured repository of the OCI format
     * @param below
     *            the part of the request path below the repository's request path
     */
    public void send(final RoutingContext context, final Grant grant, final String repository, final String below) {
        final var oci = this.get(repository);
        OciFile.of(below).ifPresentOrElse(
                file -> this.responder.send(context, grant, oci.resource(file), oci.source(file), dialect(file)),
                () -> FillResponder.answer(context, Status.NOT_FOUND, Optional.of(OciError.NAME_UNKNOWN.json())));
    }

    private static Dialect dialect(final OciFile file) {
        return switch (file) {
            case OciFile.Blob blob -> new BlobDialect(blob.digest());
        };
    }

    /** The client asked for exactly this digest, so it is named whether the content has been verified yet or not. */
    private record BlobDialect(Digest digest) implements Dialect {

        @Override
        public Map<String, String> headers(final Optional<Digest> sha256) {
            return Map.of("Docker-Content-Digest", this.digest.toString());
        }

        @Override
        public Optional<String> refusal(final Status status) {
            return switch (status) {
                case NOT_FOUND -> Optional.of(OciError.BLOB_UNKNOWN.json());
                case FORBIDDEN -> Optional.of(OciError.DENIED.json());
                default -> Optional.empty();
            };
        }
    }
}
