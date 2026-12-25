package de.vptr.nucleus.app;

import java.util.Objects;
import java.util.Optional;

import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.jboss.resteasy.reactive.server.ServerRequestFilter;

import de.vptr.nucleus.core.http.RequestPath;
import io.vertx.ext.web.RoutingContext;

/**
 * Refuses a REST request whose path has no {@linkplain RequestPath#canonical canonical form}, and keeps that form for
 * the resource. Resources take the path from {@link #path}, never from the request. Routes outside Quarkus REST, such
 * as static resources, do not pass through it.
 */
public class PathFilter {

    private static final String PATH = PathFilter.class.getName() + ".path";

    /**
     * The answer to a refused request, or nothing to let it pass. It never repeats the path. It runs after
     * {@link HostFilter}, so that a request for a wrong host is told that.
     */
    @ServerRequestFilter(preMatching = true, priority = Priorities.USER + 1)
    public Optional<Response> refuseUnclearPath(final RoutingContext context) {
        final var path = RequestPath.canonical(context.request().path());
        path.ifPresent(canonical -> context.put(PATH, canonical));
        return path.isPresent() ? Optional.empty()
                : Optional.of(Response.status(Response.Status.BAD_REQUEST).type(MediaType.TEXT_PLAIN_TYPE)
                        .entity("nucleus accepts only paths in plain form: no empty or dot segments, no semicolon, no "
                                + "character that needs an escape, and at most 1000 characters.")
                        .build());
    }

    /**
     * The canonical path of the request, with its leading slash.
     *
     * @throws NullPointerException
     *             if the request did not pass this filter
     */
    static String path(final RoutingContext context) {
        return Objects.requireNonNull(context.<String>get(PATH), "The request has no checked path.");
    }
}
