package de.vptr.nucleus.app;

import java.util.Optional;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.jboss.resteasy.reactive.server.ServerRequestFilter;

import de.vptr.nucleus.core.config.NucleusConfig;

/**
 * Refuses a REST request whose {@code Host} header names neither a repository's {@code publicUrl} nor the UI's host.
 * Routes outside Quarkus REST, such as static resources, do not pass through it.
 */
public class HostFilter {

    private static final int MISDIRECTED_REQUEST = 421;

    private final NucleusConfig config;

    public HostFilter(final NucleusConfig config) {
        this.config = config;
    }

    /** The answer to a refused request, or nothing to let it pass. It never repeats the header. */
    @ServerRequestFilter(preMatching = true)
    public Optional<Response> refuseUnknownHost(final HttpHeaders headers) {
        return this.config.acceptsHost(headers.getRequestHeader(HttpHeaders.HOST)) ? Optional.empty()
                : Optional.of(Response.status(MISDIRECTED_REQUEST).type(MediaType.TEXT_PLAIN_TYPE)
                        .entity("The Host of this request matches no publicUrl and no ui.host in the nucleus "
                                + "configuration. X-Forwarded-Port, -Proto and -Ssl from a trusted proxy change its "
                                + "port.")
                        .build());
    }
}
