package de.vptr.nucleus.core.parse;

import java.io.IOException;
import java.io.InputStream;

/**
 * Fails with a {@link RefusedDocumentException} once more bytes than allowed have been read. What is skipped counts
 * too, because it is read.
 */
final class BoundedStream extends InputStream {

    private final InputStream content;
    private final long maxBytes;
    private final String what;
    private long count;

    /** {@code what} names what is bounded and starts the text of the refusal. */
    BoundedStream(final InputStream content, final long maxBytes, final String what) {
        this.content = content;
        this.maxBytes = maxBytes;
        this.what = what;
    }

    @Override
    public int read() throws IOException {
        final var one = new byte[1];
        return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        final var read = this.content.read(buffer, offset, length);
        this.count += Math.max(read, 0);
        if (this.count > this.maxBytes) {
            throw new RefusedDocumentException(this.what + " larger than the " + this.maxBytes + " bytes allowed");
        }
        return read;
    }

    /** Starts counting anew. */
    void restart() {
        this.count = 0;
    }

    @Override
    public void close() throws IOException {
        this.content.close();
    }
}
