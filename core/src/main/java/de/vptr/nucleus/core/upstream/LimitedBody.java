package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.InputStream;

import org.apache.hc.client5.http.classic.methods.HttpGet;

/**
 * The body of an answer. It refuses more bytes than allowed, and replaces the library's exceptions, whose text can
 * quote what the server sent. Closing cancels the request: closing the library's stream would read the rest first.
 */
final class LimitedBody extends InputStream {

    private final InputStream content;
    private final long maxBytes;
    private final HttpGet request;
    private final String host;
    private long count;

    LimitedBody(final InputStream content, final long maxBytes, final HttpGet request, final String host) {
        this.content = content;
        this.maxBytes = maxBytes;
        this.request = request;
        this.host = host;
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
            throw new IOException(this.host + ": " + e.getClass().getSimpleName());
        }
        this.count += Math.max(read, 0);
        if (this.count > this.maxBytes) {
            throw new IOException(this.host + ": a body larger than allowed");
        }
        return read;
    }

    @Override
    public void close() {
        this.request.cancel();
    }
}
