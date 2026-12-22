package de.vptr.nucleus.app.fill;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import jakarta.inject.Singleton;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;

import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.core.http.HttpServerRequest;

/** Hosts what a test does with its requests, as the production endpoints will: on a virtual thread. */
@Path("/fills/{name}")
@Singleton
public class FillEndpoint {

    private final Map<String, Consumer<HttpServerRequest>> handlers = new ConcurrentHashMap<>();

    /**
     * Passes the request to its test. One that a test left behind, on a connection already closed, may come too late.
     */
    @GET
    @RunOnVirtualThread
    public void get(@PathParam("name") final String name, @Context final HttpServerRequest request) {
        this.handlers.getOrDefault(name, late -> {
        }).accept(request);
    }

    void handle(final String name, final Consumer<HttpServerRequest> handler) {
        this.handlers.put(name, handler);
    }

    /** Forgets the handlers, which hold on to all the content they serve. */
    void clear() {
        this.handlers.clear();
    }
}
