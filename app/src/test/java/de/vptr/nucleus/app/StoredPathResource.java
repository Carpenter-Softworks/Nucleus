package de.vptr.nucleus.app;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;

import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.ext.web.RoutingContext;

/** Answers with what {@link PathFilter} stored, on a virtual thread as the production endpoints will. */
@Path("stored")
public class StoredPathResource {

    @GET
    @Path("{rest:.*}")
    @RunOnVirtualThread
    public String stored(@Context final RoutingContext context) {
        return PathFilter.path(context);
    }

    /** What a resource gets that no request reached through the filter. */
    @GET
    @Path("forgotten")
    @RunOnVirtualThread
    public String forgotten(@Context final RoutingContext context) {
        context.data().keySet().removeIf(key -> key.startsWith(PathFilter.class.getName()));
        try {
            return PathFilter.path(context);
        } catch (final IllegalStateException e) {
            return String.valueOf(e.getMessage());
        }
    }
}
