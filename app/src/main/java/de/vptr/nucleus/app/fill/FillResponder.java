package de.vptr.nucleus.app.fill;

import java.io.IOException;
import java.nio.ByteBuffer;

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
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;

/**
 * Answers a GET request with a resource, possibly while it is still being fetched.
 *
 * <p>
 * A client that gets content is told its {@code Content-Length}, and that response ends normally only after the reader
 * said that there is no more, which means that the content is verified. In every other case the connection is closed.
 * So the client can always tell that content was refused, and no other response follows on that connection.
 */
public final class FillResponder {

    private static final int CHUNK = 64 * 1024;
    private static final String RETRY_AFTER_SECONDS = "30";

    private final FillListener listener;

    /**
     * Uses a listener for the failures that the one of {@link CacheFills} does not hear of because no fill failed: the
     * index or a stored file cannot be read. Neither hears of a request refused for want of a place to wait or to read.
     */
    public FillResponder(final FillListener listener) {
        this.listener = listener;
    }

    /**
     * Sends the resource and returns when the response is over: a 200 with the content, complete or cut off, an empty
     * 503 if a limit is reached, or an empty 502 if there is no content for another reason. The caller must not have
     * begun the response and must leave it alone afterwards; headers it set go out with whichever response it is.
     *
     * <p>
     * This blocks for as long as the upstream and the client take, so it belongs on a virtual thread. A client that
     * disconnects ends it at the next write, which waits for the upstream's next bytes. One that only stops reading
     * holds the thread and the reader until the server's idle timeout.
     *
     * <p>
     * It is for GET only, and does not check. Quarkus REST also calls a GET method for HEAD, where this would fetch and
     * read everything to send nothing. A {@code Range} is ignored: the answer is the whole content. Over HTTP/2,
     * closing the connection ends the other requests on it too, and the stream may still end normally before that, so
     * that only the missing bytes tell the client.
     *
     * @param client
     *            whom to charge for a fill, see {@link CacheFills#request}
     */
    public void send(final HttpServerRequest request, final CacheFills fills, final Resource resource,
            final String client, final ContentSource source) {
        final var response = request.response();
        final BlobReader reader;
        try {
            reader = fills.request(resource, client, source).open();
        } catch (final IOException e) {
            this.report(resource, e);
            refuse(response, e instanceof final FillException refusal && refusal.reason() == Reason.BUSY);
            return;
        }
        try (reader) {
            response.putHeader(HttpHeaders.CONTENT_LENGTH, Long.toString(reader.length()));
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

    private void report(final Resource resource, final IOException failure) {
        if (!(failure instanceof FillException)) {
            this.listener.failed(resource.key(), failure);
        }
    }

    private static void refuse(final HttpServerResponse response, final boolean busy) {
        if (busy) {
            response.putHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        }
        await(response.setStatusCode((busy ? Status.SERVICE_UNAVAILABLE : Status.BAD_GATEWAY).getStatusCode()).end());
    }

    /** Waits for Vert.x and tells whether it succeeded. A connection that closes fails whatever is pending on it. */
    private static boolean await(final Future<Void> operation) {
        return operation.toCompletionStage().handle((nothing, failure) -> failure == null).toCompletableFuture().join();
    }
}
