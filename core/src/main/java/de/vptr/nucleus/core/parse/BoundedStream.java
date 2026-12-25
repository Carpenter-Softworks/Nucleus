package de.vptr.nucleus.core.parse;

import java.io.IOException;
import java.io.InputStream;

/** Fails once more bytes than allowed have been read. What is skipped counts too, because it is read. */
final class BoundedStream extends InputStream {

    private final InputStream content;
    private final long maxBytes;
    private long count;

    BoundedStream(final InputStream content, final long maxBytes) {
        this.content = content;
        this.maxBytes = maxBytes;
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
            throw new IOException("Larger than the " + this.maxBytes + " bytes allowed");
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
