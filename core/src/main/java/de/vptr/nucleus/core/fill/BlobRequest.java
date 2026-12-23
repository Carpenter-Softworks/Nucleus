package de.vptr.nucleus.core.fill;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.AsynchronousCloseException;
import java.util.Optional;

import de.vptr.nucleus.core.store.Resource;

/**
 * One request for a resource, which any thread can call off while another is blocked in {@link #open} or in a read.
 * {@link CacheFills#request} makes it.
 */
public final class BlobRequest implements Closeable {

    private final CacheFills fills;
    private final Resource resource;
    private final String client;
    private final ContentSource source;
    /*
     * Both volatile: open sets the watcher and then looks at closed, close does it the other way round, so one of the
     * two sees the other and closes the watcher.
     */
    private volatile Optional<Fill.Watcher> watcher = Optional.empty();
    private volatile boolean closed;

    BlobRequest(final CacheFills fills, final Resource resource, final String client, final ContentSource source) {
        this.fills = fills;
        this.resource = resource;
        this.client = client;
        this.source = source;
    }

    /**
     * Opens the resource, for the caller to close. It is called at most once. If the resource is not stored, this joins
     * the fill that is under way for it or starts one, and waits until there is a byte to read or the fill is over. So
     * content of up to 64 KiB, or without a declared length, is {@linkplain CacheFills verified} by the time this
     * returns, and its failure is thrown here. The index is searched before any of the {@link FillLimits} applies, so a
     * request in that search does not count as pending.
     *
     * @throws FillException
     *             with {@link FillException.Reason#BUSY} if there is no place for this request, its reader or its fill,
     *             {@link FillException.Reason#NOT_FOUND} if the upstream says that there is no such content, or
     *             {@link FillException.Reason#FAILED} if the fill failed otherwise; the next request tries again. Its
     *             message and cause can name a client, an upstream or a digest: they are for the log, never for the
     *             client
     * @throws AsynchronousCloseException
     *             if this request is closed before there is a reader
     * @throws InterruptedIOException
     *             if the thread is interrupted while it waits; it stays interrupted
     * @throws IOException
     *             if the store cannot be read
     */
    public BlobReader open() throws IOException {
        if (this.closed) {
            throw new AsynchronousCloseException();
        }
        return this.fills.serve(this.resource, this.client, this.source, joined -> {
            this.watcher = Optional.of(joined);
            if (this.closed) {
                joined.close();
            }
        });
    }

    /**
     * Calls the request off: {@link #open} throws, and so does a read of its reader that waits for the fill. The reader
     * still needs closing. This can be called at any time and from any thread, does not block on I/O, and has no effect
     * the second time.
     */
    @Override
    public void close() {
        this.closed = true;
        this.watcher.ifPresent(Fill.Watcher::close);
    }
}
