package de.vptr.nucleus.app.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

import jakarta.inject.Singleton;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.core.access.UiPass;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.RoutingContext;

/**
 * Writes what the UI answers to a GET or HEAD request, with the same header fields against misuse in a browser. What is
 * answered before a request gets to the UI, such as a refused path, has none of them. A page and the stylesheet need a
 * {@link UiPass}; a fixed text does not. Each method takes a GET or HEAD request whose response is not begun, and
 * returns when the response is over.
 */
@Singleton
final class UiResponder {

    private static final Map<String,
            String> GUARDS = Map.of("Content-Security-Policy",
                    "default-src 'none'; style-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
                    "X-Content-Type-Options", "nosniff", "Cross-Origin-Resource-Policy", "same-origin",
                    HttpHeaders.CACHE_CONTROL, "no-store");

    private final byte[] stylesheet;

    UiResponder() throws IOException {
        try (var file = Objects.requireNonNull(UiResponder.class.getResourceAsStream("/ui/ui.css"))) {
            this.stylesheet = file.readAllBytes();
        }
    }

    void page(final RoutingContext context, final UiPass pass, final String html) {
        write(context, Status.OK, "text/html;charset=UTF-8", html.getBytes(StandardCharsets.UTF_8));
    }

    void stylesheet(final RoutingContext context, final UiPass pass) {
        write(context, Status.OK, "text/css;charset=UTF-8", this.stylesheet);
    }

    /** A fixed text, which holds nothing of the request or of what nucleus knows. */
    void text(final RoutingContext context, final Status status, final String text) {
        write(context, status, "text/plain;charset=UTF-8", text.getBytes(StandardCharsets.UTF_8));
    }

    /** For a path that names no page, or a listing without content. */
    void notFound(final RoutingContext context) {
        this.text(context, Status.NOT_FOUND, "nucleus has no such page.");
    }

    private static void write(final RoutingContext context, final Status status, final String type, final byte[] body) {
        final var response = context.response();
        GUARDS.forEach(response::putHeader);
        response.putHeader(HttpHeaders.CONTENT_TYPE, type)
                .putHeader(HttpHeaders.CONTENT_LENGTH, Integer.toString(body.length))
                .setStatusCode(status.getStatusCode());
        // Quarkus REST calls a GET method for a HEAD too.
        FillResponder.await(HttpMethod.HEAD.equals(context.request().method()) ? response.end()
                : response.end(Buffer.buffer(body)));
    }
}
