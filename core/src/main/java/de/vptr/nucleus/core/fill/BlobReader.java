package de.vptr.nucleus.core.fill;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Objects;

/**
 * Reads one resource's content for one request, all of it or the part that {@link #select} names, at its own pace and
 * possibly while the content still arrives. One thread reads at a time; {@link #close} can be called from any.
 *
 * <p>
 * The last 64 KiB come only after the content is {@linkplain CacheFills verified} and published. A client that was told
 * {@linkplain #description the length} therefore notices when content is refused, provided that its response is cut off
 * when {@link #read} throws and never ended normally.
 */
public final class BlobReader implements Closeable {

    private final Fill.Watcher watcher;
    private final FileChannel channel;
    private final Description description;
    private long released;
    private long position;
    /** Where reading ends. */
    private long end;

    BlobReader(final Fill.Watcher watcher, final Content content, final FileChannel channel) {
        this.watcher = watcher;
        this.channel = channel;
        this.description = content.description();
        this.released = content.released();
        this.end = this.description.length();
    }

    /** What to tell the client about the content, whichever part of it is read. */
    public Description description() {
        return this.description;
    }

    /**
     * Restricts reading to a part of the content. Only before the first read.
     *
     * @param offset
     *            where the part starts
     * @param count
     *            how many bytes it has
     * @throws IndexOutOfBoundsException
     *             if the part is not within the content
     * @throws IllegalStateException
     *             if the content is not verified and the part ends before it does: a response of that part would be
     *             complete without the last bytes, which are held back until the content is verified
     */
    public void select(final long offset, final long count) {
        final var length = this.description.length();
        Objects.checkFromIndexSize(offset, count, length);
        if (this.description.sha256().isEmpty() && offset + count < length) {
            throw new IllegalStateException("Content that is not verified cannot end before its " + length + " bytes");
        }
        this.position = offset;
        this.end = offset + count;
    }

    /**
     * Reads the next bytes, waiting until there are some.
     *
     * @return the number of bytes read, or -1 once all of the content or the selected part of it was read. Reading to
     *         the end of content that was not verified when this reader was made means that it is verified now
     * @throws FillException
     *             if the content will not be complete. Its message and cause can name a client, an upstream or a
     *             digest: they are for the log, never for the client
     * @throws IOException
     *             if the file is damaged or cannot be read, the thread is interrupted, or the reader or its request is
     *             closed
     */
    public int read(final ByteBuffer target) throws IOException {
        if (this.position == this.end) {
            return -1;
        }
        // Beyond it, if the selected part starts in what is held back.
        if (this.position >= this.released) {
            this.released = this.watcher.awaitBeyond(this.position).released();
        }
        final var window = target.slice(target.position(),
                (int) Math.min(target.remaining(), Math.min(this.released, this.end) - this.position));
        final var count = this.channel.read(window, this.position);
        if (count < 0) {
            throw new EOFException(
                    "The file ends after " + this.position + " of " + this.description.length() + " bytes");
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
