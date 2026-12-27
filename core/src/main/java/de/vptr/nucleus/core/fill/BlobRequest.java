package de.vptr.nucleus.core.fill;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.AsynchronousCloseException;
import java.util.Optional;

import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.StoredBlob;

/**
 * One request for a resource: for its content with {@link #open}, or for what to say about it with {@link #describe}.
 * One of the two is called, once. Any thread can call the request off while another is blocked in it or in a read.
 * {@link CacheFills#request} makes it, and {@link CacheFills#stored} one that only ever serves the copy that it found.
 */
public final class BlobRequest implements Closeable {

    private final CacheFills fills;
    private final Resource resource;
    private final Origin origin;
    /*
     * Both volatile: open or describe sets the watcher and then looks at closed, close does it the other way round, so
     * one of the two sees the other and closes the watcher.
     */
    private volatile Optional<Fill.Watcher> watcher = Optional.empty();
    private volatile boolean closed;

    /** Where the content comes from. */
    sealed interface Origin {

        /** The store or, where that has nothing current, a fill. */
        record Cache(String client, ContentSource source) implements Origin {
        }

        /** This stored copy and nothing else. */
        record Copy(StoredBlob blob) implements Origin {
        }
    }

    BlobRequest(final CacheFills fills, final Resource resource, final Origin origin) {
        this.fills = fills;
        this.resource = resource;
        this.origin = origin;
    }

    /**
     * Opens the resource, for the caller to close. If the resource is not stored and current, this joins the fill that
     * is under way for it or starts one, and waits until there is a byte to read or the fill is over, but for a stale
     * copy no longer than {@link FillLimits#refreshWait} from the start of the fill. So content of up to 64 KiB, or
     * without a declared length, is {@linkplain CacheFills verified} by the time this returns, and its failure is
     * thrown here. The index is searched before any of the {@link FillLimits} applies, so a request in that search does
     * not count as pending. A request from {@link CacheFills#stored} waits for nothing and only needs a place for its
     * reader.
     *
     * @throws FillException
     *             with {@link FillException.Reason#BUSY} if there is no place for this request or its reader or, with
     *             no stale copy to serve, no place for its fill or no room in the store for the content, or if that was
     *             evicted twice before it could be opened, or once for a request from {@link CacheFills#stored},
     *             {@link FillException.Reason#NOT_FOUND} if the upstream says that there is no such content,
     *             {@link FillException.Reason#DENIED} if a deny rule names the resource's path or content, also where
     *             denied stored content could not be replaced for now, or {@link FillException.Reason#FAILED} if the
     *             fill failed otherwise; the next request tries again. Its message and cause are for the log, never for
     *             the client
     * @throws AsynchronousCloseException
     *             if this request is closed before there is a reader
     * @throws InterruptedIOException
     *             if the thread is interrupted while it waits; it stays interrupted
     * @throws IOException
     *             if the store cannot be read
     */
    public BlobReader open() throws IOException {
        this.checkOpen();
        return switch (this.origin) {
            case Origin.Cache(final var client, final var source) ->
                this.fills.serve(this.resource, client, source, this::joined, () -> this.closed);
            case Origin.Copy(final var blob) ->
                this.fills.serveCopy(this.resource, blob, this::joined, () -> this.closed);
        };
    }

    /**
     * Describes the resource without giving its content, as a HEAD request needs it. Stored content that is current is
     * described from the index, without taking a place for a reader or opening the file. If the resource is not stored
     * and current, this joins the fill that is under way for it or starts one, and waits until the upstream declares
     * more than 64 KiB, which gives a description without a digest, or until the fill is over. So content of up to 64
     * KiB, or without a declared length, is described once it is {@linkplain CacheFills verified}. If only descriptions
     * asked for the fill, content declared longer than 64 KiB is not fetched at all. A stale copy is waited for as in
     * {@link #open}, and its refresh fetches the content, described only once it is published.
     *
     * @throws FillException
     *             as from {@link #open}
     * @throws AsynchronousCloseException
     *             if this request is closed before the fill can be described
     * @throws InterruptedIOException
     *             if the thread is interrupted while it waits; it stays interrupted
     * @throws IOException
     *             if the store cannot be read
     */
    public Description describe() throws IOException {
        this.checkOpen();
        return switch (this.origin) {
            case Origin.Cache(final var client, final var source) ->
                this.fills.describe(this.resource, client, source, this::joined);
            case Origin.Copy(final var blob) -> new Published(blob).description();
        };
    }

    private void checkOpen() throws AsynchronousCloseException {
        if (this.closed) {
            throw new AsynchronousCloseException();
        }
    }

    private void joined(final Fill.Watcher joined) {
        this.watcher = Optional.of(joined);
        if (this.closed) {
            joined.close();
        }
    }

    /**
     * Calls the request off: {@link #open} throws, {@link #describe} throws if it waits for the fill, and so does a
     * read of the reader that waits for the fill. The reader still needs closing. This can be called at any time and
     * from any thread, does not block on I/O, and has no effect the second time.
     */
    @Override
    public void close() {
        this.closed = true;
        this.watcher.ifPresent(Fill.Watcher::close);
    }
}
