package de.vptr.nucleus.app;

import java.time.InstantSource;
import java.util.Map;
import java.util.Optional;

import jakarta.inject.Singleton;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.core.access.AccessRules;
import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.access.Refusal;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.oci.OciError;
import io.vertx.ext.web.RoutingContext;

/**
 * Lets a request read a repository, or answers it with a refusal, which has a registry's error document for a
 * repository of the format {@code oci}.
 */
@Singleton
public class AccessCheck {

    private static final Map<Status, OciError> OCI_ERRORS =
            Map.of(Status.UNAUTHORIZED, OciError.UNAUTHORIZED, Status.FORBIDDEN, OciError.DENIED);

    private final AccessRules rules;
    private final FillLog log;

    AccessCheck(final NucleusConfig config, final FillLog log) {
        this.rules = new AccessRules(config.tokens(), InstantSource.system());
        this.log = log;
    }

    /**
     * The grant for the request, or empty if it is refused: then the response is over when this returns, so it must not
     * run on the event loop.
     */
    public Optional<Grant> check(final RoutingContext context, final HttpHeaders headers, final Repository repository,
            final String address) {
        final var authorization = headers.getRequestHeader(HttpHeaders.AUTHORIZATION);
        return switch (this.rules.check(repository, authorization, address)) {
            case final Grant grant -> Optional.of(grant);
            case final Refusal refusal -> {
                refusal.reason().ifPresent(reason -> this.log.accessRefused(repository.name(), address, reason));
                final var status = Status.fromStatusCode(refusal.status());
                if (status == Status.UNAUTHORIZED) {
                    context.response().putHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"nucleus\"");
                }
                FillResponder.answer(context, status,
                        Optional.ofNullable(repository.format() == Format.OCI ? OCI_ERRORS.get(status) : null)
                                .map(OciError::json));
                yield Optional.empty();
            }
        };
    }
}
