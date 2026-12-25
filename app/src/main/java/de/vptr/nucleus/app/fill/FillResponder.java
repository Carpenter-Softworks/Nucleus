package de.vptr.nucleus.app.fill;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.util.Map;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.core.fill.BlobReader;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.fill.FillListener;
import de.vptr.nucleus.core.store.Resource;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;

/**
 * Answers a GET request with a resource, possibly while it is still being fetched.
 *
 * <p>
 * A client that gets content is told its {@code Content-Length}, and that response ends normally only after the reader
 * said that there is no more, which means that the content is verified. If the content cannot be completed, the
 * connection is closed. So the client can always tell that content was refused, and no other response follows on that
 * connection. This holds for HTTP/1.1 only: on HTTP/2 a refused response can end normally (ADR-11), which is one reason
 * why HTTP/2 is off.
 */
public final class FillResponder {

    private static final int CHUNK = 64 * 1024;
    /** An estimate: by then some of the fills in front have most likely ended. */
    private static final String RETRY_AFTER_SECONDS = "30";

    private final CacheFills fills;
    private final FillListener listener;

    /**
     * Uses a listener for the failures that the one of {@link CacheFills} does not hear of because no fill failed: the
     * index or a stored file cannot be read. Neither hears of a request refused for want of a place to wait or to read.
     */
    public FillResponder(final CacheFills fills, final FillListener listener) {
        this.fills = fills;
        this.listener = listener;
    }

    /**
     * Sends the resource and returns when the response is over: a 200 with the content, complete or cut off, or an
     * empty refusal. That is a 405 for any method but GET, before anything is looked up, since Quarkus REST also calls
     * a GET method for HEAD; a 503 if there is no place for it; a 404 if the upstream has no such content, also where
     * it said 410; and a 502 if there is none for another reason. A stored file that fails at its first read ends
     * without any response, since the head goes out with the first bytes. A {@code Range} is ignored: the answer is the
     * whole content. Stored content goes through a buffer like any other; the zero-copy sending of ADR-12 is not built
     * (#5).
     *
     * <p>
     * The caller must not have begun the response and must leave it alone afterwards. Headers it set on the response go
     * out with every answer. The {@code headers} given here go out only with the content, because a shared cache could
     * store a refusal that carries the content's {@code Cache-Control}. They cannot replace {@code Content-Length}.
     *
     * <p>
     * This blocks for as long as the upstream and the client take, so it belongs on a virtual thread. A client that
     * leaves ends the wait at once. One that only stops reading holds the thread and the reader until the server's idle
     * timeout. A request that waited behind another on its connection still runs after the client left, and Vert.x does
     * not tell it: its wait ends only when the fill moves on or is over. Only the TLS proxy may reach this port
     * (ADR-12), and proxies normally do not queue requests like that.
     *
     * <p>
     * The listener hears from here of what the constructor names, not of a failed fill or of a client that left. An
     * unchecked exception from the lookup is a defect and leaves as it is, which makes Quarkus answer with a 500.
     *
     * @param client
     *            whom to charge for a fill, see {@link CacheFills#request}
     * @param headers
     *            for the content, such as its type and how long it may be cached
     */
    public void send(final RoutingContext context, final Resource resource, final String client,
            final ContentSource source, final Map<String, String> headers) {
        final var request = context.request();
        final var response = context.response();
        if (!HttpMethod.GET.equals(request.method())) {
            refuse(response.putHeader(HttpHeaders.ALLOW, HttpMethod.GET.name()), Status.METHOD_NOT_ALLOWED);
            return;
        }
        final var blobRequest = this.fills.request(resource, client, source);
        // Not a handler on the response: it has room for one close handler and one end handler, and vertx-web takes
        // both when anything, such as the access log, uses addEndHandler. The connection has a single close handler,
        // which belongs to Quarkus's connection limit. A virtual thread, because closing takes locks, which the event
        // loop must not wait for.
        context.addEndHandler(result -> Thread.startVirtualThread(blobRequest::close));
        // Only after that: the response is marked closed before it runs its handlers, so one of the two sees it.
        if (response.closed()) {
            blobRequest.close();
        }
        final BlobReader reader;
        try {
            reader = blobRequest.open();
        } catch (final IOException e) {
            this.report(resource, e);
            refuse(response, e);
            return;
        }
        try (reader) {
            headers.forEach(response::putHeader);
            response.putHeader(HttpHeaders.CONTENT_LENGTH, Long.toString(reader.description().length()));
            final var buffer = ByteBuffer.allocate(CHUNK);
            var connected = true;
            while (connected && reader.read(buffer.clear()) >= 0) {
                connected = await(response.write(Buffer.buffer().appendBytes(buffer.array(), 0, buffer.position())));
            }
            if (connected) {
                await(response.end());
            }
        } catch (final IOException e) {
            this.report(resource, e);
        } finally {
            if (!response.ended()) {
                // Awaited, because Quarkus may end the response next, which lets a request that waits behind it go on.
                await(request.connection().close());
            }
        }
    }

    /** A failed fill was reported by {@link CacheFills}, and a request that was called off has not failed. */
    private void report(final Resource resource, final IOException failure) {
        final var calledOff =
                failure instanceof AsynchronousCloseException && !(failure instanceof ClosedByInterruptException);
        if (!(failure instanceof FillException || calledOff)) {
            this.listener.failed(resource.key(), failure);
        }
    }

    private static void refuse(final HttpServerResponse response, final IOException failure) {
        final var reason = failure instanceof final FillException refusal ? refusal.reason() : Reason.FAILED;
        if (reason == Reason.BUSY) {
            response.putHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        }
        refuse(response, switch (reason) {
            case BUSY -> Status.SERVICE_UNAVAILABLE;
            case NOT_FOUND -> Status.NOT_FOUND;
            case FAILED -> Status.BAD_GATEWAY;
        });
    }

    private static void refuse(final HttpServerResponse response, final Status status) {
        await(response.setStatusCode(status.getStatusCode()).end());
    }

    /** Waits for Vert.x and tells whether it succeeded. A connection that closes fails whatever is pending on it. */
    private static boolean await(final Future<Void> operation) {
        return operation.toCompletionStage().handle((nothing, failure) -> failure == null).toCompletableFuture().join();
    }
}
