package de.vptr.nucleus.app;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;

import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.ext.web.RoutingContext;

/** Answers with what {@link PathFilter} stored, on a virtual thread. */
@Path("stored")
public class StoredPathResource {

    @GET
    @Path("{rest:.*}")
    @RunOnVirtualThread
    public String stored(@Context final RoutingContext context) {
        return PathFilter.path(context);
    }
}
