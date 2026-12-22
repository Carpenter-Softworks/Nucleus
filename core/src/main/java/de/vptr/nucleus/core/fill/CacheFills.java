package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.fill.Fill.Watcher;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StoredBlob;

/**
 * Serves resources from the {@link BlobStore} and fills it from an {@link Upstream} where they are missing. However
 * many requests miss a resource at once, it is fetched once, and all of them read the one growing file. Safe for
 * concurrent use.
 *
 * <p>
 * The fill does not depend on the request that started it: it continues when that request ends, within
 * {@link FillLimits#unwatchedBytes}. No reader gets the last 64 KiB before the content is verified and published;
 * {@link Content} says why that holds.
 */
public final class CacheFills {

    private final BlobStore store;
    private final FillListener listener;
    private final Executor executor;
    private final Fetcher fetcher;
    private final Quota pending;
    private final Quota readers;
    /** Guards every {@link Fill} and {@link #joinable}. Nothing that can block runs under it. */
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<ResourceKey, Fill> joinable = new HashMap<>();

    /**
     * Sets up the fills of one store.
     *
     * @param executor
     *            runs each fill, which blocks for as long as it takes, in a thread of its own. It can refuse a fill by
     *            throwing, which fails that fill, but must run each one it accepts
     */
    public CacheFills(final BlobStore store, final FillLimits limits, final FillListener listener,
            final Executor executor) {
        this(store, limits, listener, executor, System::nanoTime);
    }

    CacheFills(final BlobStore store, final FillLimits limits, final FillListener listener, final Executor executor,
            final LongSupplier nanoClock) {
        this.store = store;
        this.listener = listener;
        this.executor = executor;
        this.fetcher = new Fetcher(store, limits, nanoClock);
        this.pending = new Quota("places for pending requests", limits.pendingRequests());
        this.readers = new Quota("places for readers", limits.openReaders());
    }

    /**
     * Opens a resource, for the caller to close. If it is not stored, this joins the fill that is under way for its key
     * or starts one, and waits until there is a byte to read or the fill is over. So content of up to 64 KiB, or
     * without a declared length, is verified by the time this returns, and its failure is thrown here.
     *
     * @param client
     *            whom to charge for the fill if this request starts it; joining one is free
     * @param upstream
     *            used only if this request starts the fill
     * @throws FillException
     *             with {@link FillException.Reason#BUSY} if a limit is reached, or {@link FillException.Reason#FAILED}
     *             if the fill failed; the next request tries again. Its message and cause can name a client, an
     *             upstream or a digest: they are for the log, never for the client
     * @throws IOException
     *             if the store cannot be read or the thread is interrupted
     */
    public BlobReader open(final Resource resource, final String client, final Upstream upstream) throws IOException {
        final var stored = this.store.find(resource.key());
        final var watcher = stored.isPresent() ? this.watch(resource.key(), stored.get()) : this.join(resource.key());
        try {
            if (stored.isEmpty()) {
                if (watcher.isFirst()) {
                    this.start(watcher.fill(), resource, client, upstream);
                }
                watcher.awaitBeyond(0);
                watcher.exchange(this.readers);
            }
            return watcher.read();
        } catch (final IOException | RuntimeException | Error e) {
            watcher.close();
            throw e;
        }
    }

    /** Stored content is read like that of a fill which is already over. */
    private Watcher watch(final ResourceKey key, final StoredBlob blob) throws FillException {
        this.readers.take();
        final var over = new Fill(key, this.lock, this.joinable);
        over.end(new Published(blob));
        return over.watch(this.readers);
    }

    private Watcher join(final ResourceKey key) throws FillException {
        this.lock.lock();
        try {
            this.pending.take();
            return this.joinable.computeIfAbsent(key, missing -> new Fill(missing, this.lock, this.joinable))
                    .watch(this.pending);
        } finally {
            this.lock.unlock();
        }
    }

    private void start(final Fill fill, final Resource resource, final String client, final Upstream upstream) {
        try {
            this.executor.execute(() -> this.run(fill, resource, client, upstream));
        } catch (final RuntimeException | Error e) {
            this.end(fill, new Failed(new IOException("No thread for the fill", e)));
        }
    }

    /** The fill has failed until it proves otherwise, so that nothing thrown here leaves its requests waiting. */
    private void run(final Fill fill, final Resource resource, final String client, final Upstream upstream) {
        FillState outcome = new Failed(new IOException("The fill died of an error, which its thread reports"));
        try {
            outcome = new Published(this.fetcher.provide(fill, resource, client, upstream));
        } catch (final IOException e) {
            outcome = new Failed(e);
        } catch (final RuntimeException e) {
            outcome = new Failed(new IOException(e));
        } finally {
            this.end(fill, outcome);
        }
    }

    private void end(final Fill fill, final FillState outcome) {
        fill.end(outcome);
        if (outcome instanceof Failed(final var cause)) {
            this.listener.failed(fill.key(), cause);
        }
    }

    /** Requests in {@link #open} that have nothing to read yet. */
    int pendingRequests() {
        return this.pending.taken();
    }

    /** Readers not closed yet. */
    int openReaders() {
        return this.readers.taken();
    }

    /** Fills that requests can join. */
    int joinableFills() {
        this.lock.lock();
        try {
            return this.joinable.size();
        } finally {
            this.lock.unlock();
        }
    }

    /** Threads parked until a fill moves on, whether in {@link #open} or in {@link BlobReader#read}. */
    int waitingThreads() {
        this.lock.lock();
        try {
            return this.joinable.values().stream().mapToInt(Fill::waitingThreads).sum();
        } finally {
            this.lock.unlock();
        }
    }
}
