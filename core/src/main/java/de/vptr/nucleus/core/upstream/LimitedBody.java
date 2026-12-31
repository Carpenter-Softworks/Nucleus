package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future.State;

import org.apache.hc.client5.http.classic.methods.HttpGet;

import de.vptr.nucleus.core.digest.RefusedContentException;

/**
 * The body of an answer. It refuses more bytes than allowed, ends when its time is up, and replaces the library's
 * exceptions, whose text can quote what the server sent. Closing cancels the request: closing the library's stream
 * would read the rest first.
 */
final class LimitedBody extends InputStream {

    private final InputStream content;
    private final long maxBytes;
    private final HttpGet request;
    private final String host;
    /** The client's timeout is for one read of its socket, and a single read here can take any number of those. */
    private final CompletableFuture<Void> timer;
    private long count;

    LimitedBody(final InputStream content, final long maxBytes, final HttpGet request, final String host,
            final Duration time) {
        this.content = content;
        this.maxBytes = maxBytes;
        this.request = request;
        this.host = host;
        this.timer = Timeouts.cancelAfter(time, request);
    }

    @Override
    public int read() throws IOException {
        final var one = new byte[1];
        return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    @Override
    @SuppressWarnings("PMD.PreserveStackTrace") // its text can quote what the server sent
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        final int read;
        try {
            read = this.content.read(buffer, offset, length);
        } catch (final IOException | RuntimeException e) {
            final var text = this.host + ": " + e.getClass().getSimpleName();
            // Not a broken body, which would let a stale copy stand in and blame the upstream.
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException(text);
            }
            throw new BrokenBodyException(
                    this.timer.state() == State.SUCCESS ? this.host + ": the body took too long" : text);
        }
        this.count += Math.max(read, 0);
        if (this.count > this.maxBytes) {
            throw new RefusedContentException(this.host + ": a body larger than allowed");
        }
        return read;
    }

    @Override
    public void close() {
        this.timer.cancel(false);
        this.request.cancel();
    }
}
