package de.vptr.nucleus.core.fill;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Reads one resource's content for one request, from the start and at its own pace, possibly while the content still
 * arrives. One thread reads at a time; {@link #close} can be called from any.
 *
 * <p>
 * The last 64 KiB come only after the content is {@linkplain CacheFills verified} and published. A client that was told
 * {@link #length} therefore notices when content is refused, provided that its response is cut off when {@link #read}
 * throws and never ended normally.
 */
public final class BlobReader implements Closeable {

    private final Fill.Watcher watcher;
    private final FileChannel channel;
    private final long length;
    private long released;
    private long position;

    BlobReader(final Fill.Watcher watcher, final Content content, final FileChannel channel) {
        this.watcher = watcher;
        this.channel = channel;
        this.length = content.length();
        this.released = content.released();
    }

    /** The length of the complete content: as long as it is not verified, what the upstream declared. */
    public long length() {
        return this.length;
    }

    /**
     * Reads the next bytes, waiting until there are some.
     *
     * @return the number of bytes read, or -1 once all {@link #length} bytes were read, which means that the content is
     *         verified
     * @throws FillException
     *             if the content will not be complete. Its message and cause can name a client, an upstream or a
     *             digest: they are for the log, never for the client
     * @throws IOException
     *             if the file is damaged or cannot be read, the thread is interrupted, or the reader or its request is
     *             closed
     */
    public int read(final ByteBuffer target) throws IOException {
        if (this.position == this.length) {
            return -1;
        }
        if (this.position == this.released) {
            this.released = this.watcher.awaitBeyond(this.position).released();
        }
        final var window =
                target.slice(target.position(), (int) Math.min(target.remaining(), this.released - this.position));
        final var count = this.channel.read(window, this.position);
        if (count < 0) {
            throw new EOFException("The file ends after " + this.position + " of " + this.length + " bytes");
        }
        target.position(target.position() + count);
        this.position += count;
        return count;
    }

    /** Ends the reading, also one that waits in another thread, which then throws. Closing again has no effect. */
    @Override
    public void close() throws IOException {
        try (this.watcher) {
            this.channel.close();
        }
    }
}
