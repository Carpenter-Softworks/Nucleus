package de.vptr.nucleus.app.fixture;

import java.net.URI;
import java.util.Map;
import java.util.function.Supplier;

import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.UriInfo;

import org.jboss.resteasy.reactive.RestPath;

import io.quarkus.vertx.http.runtime.filters.Filters;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;

/**
 * Deliberate violations of the request fences, never scanned as production code. Without a {@code @Path}, Quarkus
 * serves none of it.
 */
public final class RequestBoundaryFixture {

    private RequestBoundaryFixture() {
    }

    /** Reaches {@code UriInfo} without naming it. */
    public static URI uriInfo(final ContainerRequestContext context) {
        return context.getUriInfo().getBaseUri();
    }

    public static URI uriInfoViaSubtype(final UriInfoSubtype info) {
        return info.getBaseUri();
    }

    /** The overload with an argument. */
    public static HostAndPort authority(final HttpServerRequest request) {
        return request.authority(true);
    }

    @SuppressWarnings("deprecation") // the fence covers it for as long as it exists
    public static String host(final HttpServerRequest request) {
        return request.host();
    }

    public static String absoluteUri(final HttpServerRequest request) {
        return request.absoluteURI();
    }

    public static String scheme(final HttpServerRequest request) {
        return request.scheme();
    }

    public static String schemeViaSubtype(final RequestSubtype request) {
        return request.scheme();
    }

    public static Supplier<String> schemeViaReference(final HttpServerRequest request) {
        return request::scheme;
    }

    public static String path(final HttpServerRequest request) {
        return request.path();
    }

    public static String uri(final HttpServerRequest request) {
        return request.uri();
    }

    public static String pathViaSubtype(final RequestSubtype request) {
        return request.path();
    }

    public static Supplier<String> uriViaReference(final HttpServerRequest request) {
        return request::uri;
    }

    public static String normalizedPath(final RoutingContext context) {
        return context.normalizedPath();
    }

    public static String contextPathParam(final RoutingContext context) {
        return context.pathParam("name");
    }

    public static Map<String, String> contextPathParams(final RoutingContext context) {
        return context.pathParams();
    }

    public static String restPath(@RestPath final String name) {
        return name;
    }

    public static String pathParam(@PathParam("name") final String name) {
        return name;
    }

    /** No violation: the type itself is allowed. */
    public static HttpConnection connection(final HttpServerRequest request) {
        return request.connection();
    }

    public static Object router(final Vertx vertx) {
        return Router.router(vertx);
    }

    public static Object route(final Route route) {
        return route;
    }

    /** Reaches {@code Route} without naming it. */
    public static String routeViaContext(final RoutingContext context) {
        return context.currentRoute().getName();
    }

    public static Object routeHandler() {
        return BodyHandler.create();
    }

    /** Reaches {@code Session}, no route, without naming it. */
    public static String sessionViaContext(final RoutingContext context) {
        return context.session().id();
    }

    public static Object filters(final Filters filters) {
        return filters;
    }

    @POST
    public static void post() {
    }

    @PUT
    public static void put() {
    }

    @PATCH
    public static void patch() {
    }

    @DELETE
    public static void delete() {
    }

    /** Inherits every method of {@code UriInfo}. */
    public interface UriInfoSubtype extends UriInfo {
    }

    /** Inherits the banned methods. */
    public interface RequestSubtype extends HttpServerRequest {
    }

    /** A write method that JAX-RS has no annotation for. */
    @HttpMethod("MKCOL")
    public @interface Custom {
    }
}
