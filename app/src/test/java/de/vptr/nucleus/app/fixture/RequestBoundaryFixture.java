package de.vptr.nucleus.app.fixture;

import java.net.URI;
import java.util.function.Supplier;

import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.UriInfo;

import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;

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

    /** No violation: the type itself is allowed. */
    public static HttpConnection connection(final HttpServerRequest request) {
        return request.connection();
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
