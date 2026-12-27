package de.vptr.nucleus.app.fill;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.fill.BlobReader;
import de.vptr.nucleus.core.fill.BlobRequest;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.Description;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.fill.FillListener;
import de.vptr.nucleus.core.http.Answer;
import de.vptr.nucleus.core.store.Resource;
import io.netty.buffer.Unpooled;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;

/**
 * Answers a GET or HEAD request with a resource, possibly while it is still being fetched, or with the checksum of one.
 *
 * <p>
 * A client that gets content is told its {@code Content-Length}, and a response with content ends normally only after
 * the reader said that there is no more, which means that the content is verified. If the content cannot be completed,
 * the connection is closed. So the client can always tell that content was refused, and no other response follows on
 * that connection. This holds for HTTP/1.1 only: on HTTP/2 a refused response can end normally (ADR-11), which is one
 * reason why HTTP/2 is off.
 *
 * <p>
 * A stored copy that stands in for a failed or slow refresh is answered like any verified content: the client is not
 * told that it is stale (ADR-23).
 */
public final class FillResponder {

    /** What {@link #read(RoutingContext, Grant, Resource, ContentSource, ContentReading)} does with a document. */
    @FunctionalInterface
    public interface ContentReading<T> {

        /** Makes something of the content. It may end before the content does, and may close it. */
        T read(InputStream content) throws IOException;
    }

    private static final int CHUNK = 64 * 1024;
    /** The most that a {@code read} which gives bytes takes, whatever a chunk holds. Its source allows no more. */
    private static final int MAX_READ = 64 * 1024;
    /** An estimate: by then some of the fills in front have most likely ended. */
    private static final String RETRY_AFTER_SECONDS = "30";
    private static final String NO_STORE = "no-store";
    private static final String PRIVATE = "private";
    private static final Map<String,
            String> GUARDS = Map.of("X-Content-Type-Options", "nosniff", "Content-Security-Policy",
                    "default-src 'none'; sandbox", "Content-Disposition", "attachment", "Cross-Origin-Resource-Policy",
                    "same-origin");
    /** For the answers to which no format adds anything. */
    private static final Dialect PLAIN = fixed(Map.of());

    private final CacheFills fills;
    private final FillListener listener;

    /**
     * Uses a listener for the failures that the one of {@link CacheFills} does not hear of because no fill failed: the
     * index or a stored file cannot be read, or a {@link ContentReading} failed. Neither hears of a request refused for
     * want of a place to wait or to read.
     */
    public FillResponder(final CacheFills fills, final FillListener listener) {
        this.fills = fills;
        this.listener = listener;
    }

    /** The fills that run now, as {@link CacheFills#runningFills} counts them. */
    public int runningFills() {
        return this.fills.runningFills();
    }

    /**
     * Sends the resource and returns when the response is over. A HEAD, for which Quarkus REST calls a GET method too,
     * gets the head that a GET of verified content would get. A large missing resource is not downloaded for it if the
     * upstream declares a length, unless a stale copy of it is stored. A GET of verified content can ask for a range of
     * it, or whether it changed: {@link Answer} decides status, part and header fields for both (ADR-20). Content that
     * is not verified yet is always sent whole. Any other method counts as a GET, so the caller must accept none.
     *
     * <p>
     * Where there is no content to answer for, the response is a refusal, empty unless a {@link Dialect} gives it a
     * text: a 503 if there is no place for the request or no room in the store for its content; a 403 if a deny rule
     * names the resource's path or content, also where denied stored content could not be replaced for now; a 404 if
     * the upstream has no such content, also where it said 410; and a 502 if there is none for another reason. A stored
     * file that fails at its first read ends without any response, since the head of a GET goes out with the first
     * bytes. Every body goes through a buffer; zero-copy sending is not built (#68).
     *
     * <p>
     * The caller must not have begun the response and must leave it alone afterwards. Headers it set on the response go
     * out with every answer, except for those named here. The content type that the upstream gave and the
     * {@code headers} given here, which can replace it, go out with a 200, 206 or 304 only. The fields in
     * {@link Answer#HEADERS} are not the caller's to set: they are removed, and only those of {@link Answer} are sent.
     * A shared cache is told to store neither a refusal nor content that is not verified yet, nor its head, whatever
     * {@code headers} say: nothing would correct that later, and the cache could complete a range from a beginning that
     * was refused. Every other answer from a repository that needs a token is {@code private}, whatever {@code headers}
     * say, because not every proxy's cache looks at {@code Authorization}.
     *
     * <p>
     * Content comes from third parties: a browser must not run it on the origin of nucleus, and a page of another site
     * must not load it. So a 200, 206 or 304 always carries {@code X-Content-Type-Options: nosniff}, a sandboxing
     * {@code Content-Security-Policy}, {@code Content-Disposition: attachment} and
     * {@code Cross-Origin-Resource-Policy: same-origin}, and no other answer does. The caller cannot set, change or
     * drop these four.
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
     * @param grant
     *            that the request may read the resource; it says whom to charge for a fill
     * @param headers
     *            for the content, such as its type; a {@code Cache-Control} counts only for verified content that
     *            anyone may read
     * @throws IllegalArgumentException
     *             if the grant is for another repository than the resource's, before anything is done
     */
    public void send(final RoutingContext context, final Grant grant, final Resource resource,
            final ContentSource source, final Map<String, String> headers) {
        this.send(context, grant, resource, source, fixed(headers));
    }

    /**
     * {@link #send(RoutingContext, Grant, Resource, ContentSource, Map)} in the dialect of a format. Its
     * {@link Dialect#headers header fields} are treated as the {@code headers} there, and a refusal has the
     * {@link Dialect#refusal text} that it gives for the status, as {@link #answer} sends it.
     *
     * @throws IllegalArgumentException
     *             if the grant is for another repository than the resource's, before anything is done
     */
    public void send(final RoutingContext context, final Grant grant, final Resource resource,
            final ContentSource source, final Dialect dialect) {
        this.respond(context, grant, resource, this.request(context, grant, resource, source), dialect);
    }

    /**
     * Sends the resource as {@link #send} does, but only if it is stored and current, and never fetches it. A request
     * for which this returns false is untouched, so the caller can go on to find out what it needs for {@link #send}. A
     * denied copy of content that can change counts as not stored, as {@link CacheFills#stored} says. A copy that is
     * evicted before it is opened gives a 503, where {@link #send} would fetch it. This is for content that never
     * changes while what {@link #send} is to be told of it has to be looked up.
     *
     * @param grant
     *            as for {@link #send}
     * @param headers
     *            as for {@link #send}
     * @return true if the request was answered: with the stored content, or with a refusal
     * @throws IllegalArgumentException
     *             if the grant is for another repository than the resource's, before anything is done
     */
    public boolean sendStored(final RoutingContext context, final Grant grant, final Resource resource,
            final Map<String, String> headers) {
        requireCovering(grant, resource);
        final Optional<BlobRequest> stored;
        try {
            stored = this.fills.stored(resource);
        } catch (final IOException e) {
            this.report(resource, e);
            refuseFailed(context, e, PLAIN);
            return true;
        }
        stored.ifPresent(found -> this.respond(context, grant, resource, closedWith(context, found), fixed(headers)));
        return stored.isPresent();
    }

    /** What {@link #send} does once it has its request. */
    private void respond(final RoutingContext context, final Grant grant, final Resource resource,
            final BlobRequest blobRequest, final Dialect dialect) {
        final var request = context.request();
        final var response = context.response();
        final var head = HttpMethod.HEAD.equals(request.method());
        // A HEAD has no reader, and nothing to copy.
        final BlobReader reader;
        final Description description;
        try {
            reader = head ? null : blobRequest.open();
            description = reader == null ? blobRequest.describe() : reader.description();
        } catch (final IOException e) {
            this.report(resource, e);
            refuseFailed(context, e, dialect);
            return;
        }
        try (reader) {
            final var answer = begin(context, grant, head, description, dialect.headers(description.sha256()));
            if (reader == null || copy(reader, answer, response)) {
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

    /**
     * Sends the checksum of the resource's content instead of the content, as lower-case hex without a line break, and
     * returns when the response is over. {@link #send} says what holds for the grant, for refusals, for the listener
     * and for a client that leaves. The checksum is a {@code text/plain} content of its own, so status, part and header
     * fields, its {@code ETag} included, are those that {@link #send} would give a stored text.
     *
     * <p>
     * The content is read whole for every request, a HEAD too, so this is for small content only. The response begins
     * after that, so a failure on the way there, also one while reading, gives an empty refusal.
     *
     * @throws IllegalArgumentException
     *             if the grant is for another repository than the resource's, before anything is done
     */
    public void sendChecksum(final RoutingContext context, final Grant grant, final Resource resource,
            final ContentSource source, final DigestAlgorithm algorithm) {
        final var blobRequest = this.request(context, grant, resource, source);
        final byte[] checksum;
        try (var reader = blobRequest.open()) {
            checksum = checksum(reader, algorithm);
        } catch (final IOException e) {
            this.report(resource, e);
            refuseFailed(context, e, PLAIN);
            return;
        }
        final var description =
                new Description(checksum.length, Optional.of("text/plain"), Optional.of(Digest.sha256Of(checksum)));
        final var head = HttpMethod.HEAD.equals(context.request().method());
        final var answer = begin(context, grant, head, description, Map.of());
        await(context.response().end(wrap(ByteBuffer.wrap(checksum, (int) answer.offset(), (int) answer.count()))));
    }

    /**
     * Reads a small resource whole through the cache, as {@link #send} would get it, and leaves the response untouched.
     * An adapter uses this for a cached document that names another resource, which it then sends. A fill may run for
     * it. The content is read for a HEAD request too.
     *
     * <p>
     * Empty where there is no content: then the request has been answered, with the refusal that {@link #send} gives
     * without a dialect, and the caller does nothing more with it. A client that leaves ends the wait, as with
     * {@link #send}. This blocks for as long as the upstream takes, so it belongs on a virtual thread.
     *
     * @param grant
     *            as for {@link #send}
     * @throws IllegalArgumentException
     *             if the grant is for another repository than the resource's, before anything is done; or if the
     *             content is longer than 64 KiB, before any of it is read. Only content that its source limits to that
     *             is read this way
     */
    public Optional<byte[]> read(final RoutingContext context, final Grant grant, final Resource resource,
            final ContentSource source) {
        return this.readWithin(MAX_READ, context, grant, resource, source, InputStream::readAllBytes);
    }

    /**
     * Reads a cached document of any size as a stream, otherwise like
     * {@link #read(RoutingContext, Grant, Resource, ContentSource)}. This returns what {@code reading} made of it only
     * once the content was read to its end, which alone proves it whole: what {@code reading} left is read after it
     * returns. So it must do nothing that cannot be taken back before this returns.
     *
     * <p>
     * Empty where the request was answered with a refusal. If a read of the content failed, the refusal and what the
     * listener hears are those of that failure, whatever {@code reading} threw or swallowed. Any other
     * {@code IOException} of {@code reading} is reported to the listener and answered with a 502. An unchecked
     * exception leaves as it is. A client that leaves ends the reading at its next read, and is no failure.
     *
     * @param grant
     *            as for {@link #send}
     * @param reading
     *            reads the content, on this thread. It must not keep the stream, and must not return null
     * @throws IllegalArgumentException
     *             if the grant is for another repository than the resource's, before anything is done
     */
    public <T> Optional<T> read(final RoutingContext context, final Grant grant, final Resource resource,
            final ContentSource source, final ContentReading<T> reading) {
        return this.readWithin(Long.MAX_VALUE, context, grant, resource, source, reading);
    }

    private <T> Optional<T> readWithin(final long limit, final RoutingContext context, final Grant grant,
            final Resource resource, final ContentSource source, final ContentReading<T> reading) {
        try (var blobRequest = this.request(context, grant, resource, source); var reader = blobRequest.open()) {
            final var length = reader.description().length();
            if (length > limit) {
                throw new IllegalArgumentException("Content of " + length + " bytes is not read whole");
            }
            return this.readToEnd(context, resource, new ContentStream(reader, context.response()::closed), reading);
        } catch (final IOException e) {
            this.report(resource, e);
            refuseFailed(context, e, PLAIN);
            return Optional.empty();
        }
    }

    /**
     * Lets {@code reading} have the content and reads what it left. A failure of the content is thrown on, whatever
     * {@code reading} made of it; any other failure of {@code reading} is answered here.
     */
    private <T> Optional<T> readToEnd(final RoutingContext context, final Resource resource,
            final ContentStream content, final ContentReading<T> reading) throws IOException {
        try {
            final var result = reading.read(content);
            content.transferTo(OutputStream.nullOutputStream());
            return Optional.of(result);
        } catch (final IOException e) {
            content.checkFailed();
            // Not through report: whatever its type, it is not a fill's failure, which was reported already.
            this.listener.failed(resource.key(), e);
            refuse(context, Status.BAD_GATEWAY);
            return Optional.empty();
        } catch (final RuntimeException e) {
            content.checkFailed();
            throw e;
        }
    }

    /**
     * Answers a request for which there is no resource to send, such as one that names nothing nucleus serves: with the
     * empty refusal that {@link #send} gives too, which no cache may store. The caller must not have begun the
     * response. This blocks until it is over, so it must not run on the event loop.
     */
    public static void refuse(final RoutingContext context, final Status status) {
        answer(context, status, Optional.empty());
    }

    /**
     * Answers with this status and, if there is one, with this JSON text that nucleus made itself, as
     * {@code application/json}; no cache may store either. A HEAD gets neither the text nor its type or length. As with
     * {@link #refuse}, the caller must not have begun the response, and this must not run on the event loop.
     */
    public static void answer(final RoutingContext context, final Status status, final Optional<String> json) {
        final var response = context.response();
        removeReserved(response);
        response.putHeader(HttpHeaders.CACHE_CONTROL, NO_STORE).setStatusCode(status.getStatusCode());
        final var body = HttpMethod.HEAD.equals(context.request().method()) ? Optional.<String>empty() : json;
        body.ifPresent(text -> response.putHeader(HttpHeaders.CONTENT_TYPE, "application/json"));
        // Vert.x sends a text as UTF-8 and declares its length.
        await(body.map(response::end).orElseGet(response::end));
    }

    /** The same fields whatever the digest, and no text for a refusal. */
    private static Dialect fixed(final Map<String, String> headers) {
        return new Dialect() {
            @Override
            public Map<String, String> headers(final Optional<Digest> sha256) {
                return Collections.unmodifiableMap(headers);
            }

            @Override
            public Optional<String> refusal(final Status status) {
                return Optional.empty();
            }
        };
    }

    private static void requireCovering(final Grant grant, final Resource resource) {
        if (!grant.covers(resource.key())) {
            throw new IllegalArgumentException("The grant does not cover this resource");
        }
    }

    /** Makes the request for the resource's content, which is closed with the HTTP request at the latest. */
    private BlobRequest request(final RoutingContext context, final Grant grant, final Resource resource,
            final ContentSource source) {
        requireCovering(grant, resource);
        return closedWith(context, this.fills.request(resource, grant.client(), source));
    }

    /** Closes the request with the HTTP request at the latest. */
    private static BlobRequest closedWith(final RoutingContext context, final BlobRequest blobRequest) {
        // Not a handler on the response: it has room for one close handler and one end handler, and vertx-web takes
        // both when anything, such as the access log, uses addEndHandler. The connection has a single close handler,
        // which belongs to Quarkus's connection limit. A virtual thread, because closing takes locks, which the event
        // loop must not wait for.
        context.addEndHandler(result -> Thread.startVirtualThread(blobRequest::close));
        // Only after that: the response is marked closed before it runs its handlers, so one of the two sees it.
        if (context.response().closed()) {
            blobRequest.close();
        }
        return blobRequest;
    }

    /** The hex of the content's digest. Reading to the end means that the content is verified. */
    private static byte[] checksum(final BlobReader reader, final DigestAlgorithm algorithm) throws IOException {
        final var digest = algorithm.newMessageDigest();
        final var buffer = ByteBuffer.allocate((int) Math.min(CHUNK, reader.description().length()));
        while (reader.read(buffer.clear()) >= 0) {
            digest.update(buffer.flip());
        }
        return Digest.ofBytes(algorithm, digest.digest()).hex().getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Writes the part of the content that the answer names.
     *
     * @return false if the client left, so there is nothing to end
     */
    private static boolean copy(final BlobReader reader, final Answer answer, final HttpServerResponse response)
            throws IOException {
        reader.select(answer.offset(), answer.count());
        // A direct buffer pays off only if it is used often, and only a garbage collection gives its memory back.
        final var buffer =
                answer.count() > CHUNK ? ByteBuffer.allocateDirect(CHUNK) : ByteBuffer.allocate((int) answer.count());
        var connected = true;
        while (connected && reader.read(buffer.clear()) >= 0) {
            // The buffer is filled again only after the write is over.
            connected = await(response.write(wrap(buffer.flip())));
        }
        return connected;
    }

    /** Sets status and header fields, which go out with the first bytes or with the end. */
    private static Answer begin(final RoutingContext context, final Grant grant, final boolean head,
            final Description description, final Map<String, String> headers) {
        final var request = context.request();
        final var response = context.response();
        final var answer = Answer.to(head, name -> header(request, name), description.length(), description.sha256());
        final var content = answer.status() != Status.REQUESTED_RANGE_NOT_SATISFIABLE.getStatusCode();
        if (content) {
            // With a 304 too: the type can have changed while the content, and so the ETag, stayed the same.
            description.contentType().ifPresent(type -> response.putHeader(HttpHeaders.CONTENT_TYPE, type));
            headers.forEach(response::putHeader);
        }
        if (description.sha256().isEmpty() || grant.isRestricted()) {
            response.putHeader(HttpHeaders.CACHE_CONTROL, description.sha256().isEmpty() ? NO_STORE : PRIVATE);
        }
        removeReserved(response);
        answer.headers().forEach(response::putHeader);
        if (content) {
            GUARDS.forEach(response::putHeader);
        }
        response.setStatusCode(answer.status());
        return answer;
    }

    /** Removes what no caller may set. The names of Vert.x's header fields have no case. */
    private static void removeReserved(final HttpServerResponse response) {
        Answer.HEADERS.forEach(response.headers()::remove);
        GUARDS.keySet().forEach(response.headers()::remove);
    }

    private static Optional<String> header(final HttpServerRequest request, final String name) {
        final var values = request.headers().getAll(name);
        return values.isEmpty() ? Optional.empty() : Optional.of(String.join(", ", values));
    }

    @SuppressWarnings("deprecation") // It wraps without a copy, and there is no other way to in Vert.x 4.
    private static Buffer wrap(final ByteBuffer bytes) {
        return Buffer.buffer(Unpooled.wrappedBuffer(bytes));
    }

    /** A failed fill was reported by {@link CacheFills}, and a request that was called off has not failed. */
    private void report(final Resource resource, final IOException failure) {
        final var calledOff =
                failure instanceof AsynchronousCloseException && !(failure instanceof ClosedByInterruptException);
        if (!(failure instanceof FillException || calledOff)) {
            this.listener.failed(resource.key(), failure);
        }
    }

    private static void refuseFailed(final RoutingContext context, final IOException failure, final Dialect dialect) {
        final var reason = failure instanceof final FillException refusal ? refusal.reason() : Reason.FAILED;
        if (reason == Reason.BUSY) {
            context.response().putHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        }
        final var status = switch (reason) {
            case BUSY -> Status.SERVICE_UNAVAILABLE;
            case NOT_FOUND -> Status.NOT_FOUND;
            case DENIED -> Status.FORBIDDEN;
            case FAILED -> Status.BAD_GATEWAY;
        };
        answer(context, status, dialect.refusal(status));
    }

    /** Waits for Vert.x and tells whether it succeeded. A connection that closes fails whatever is pending on it. */
    public static boolean await(final Future<Void> operation) {
        return operation.toCompletionStage().handle((nothing, failure) -> failure == null).toCompletableFuture().join();
    }
}
