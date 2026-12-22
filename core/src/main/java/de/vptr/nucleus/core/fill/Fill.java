package de.vptr.nucleus.core.fill;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StagedBlob;

/**
 * What the requests for one resource share while it is filled: the {@link FillState}, and how many of them are left.
 * The fill's thread moves the state on; each request waits for it through a {@link Watcher} of its own.
 *
 * <p>
 * One lock guards every fill of a {@link CacheFills} and the map of those that can be joined. A fill is given up in the
 * same step that finds it unwatched and takes it out of the map, so nobody joins one that is being given up. It also
 * leaves the map in the same step that ends it, so a request that comes after a failure starts a new fill.
 */
final class Fill {

    private final ResourceKey key;
    private final ReentrantLock lock;
    private final Map<ResourceKey, Fill> joinable;
    private final Condition changed;
    private FillState state = new Waiting();
    private boolean started;
    private int watchers;
    private long unwatchedBytes;

    Fill(final ResourceKey key, final ReentrantLock lock, final Map<ResourceKey, Fill> joinable) {
        this.key = key;
        this.lock = lock;
        this.joinable = joinable;
        this.changed = lock.newCondition();
    }

    ResourceKey key() {
        return this.key;
    }

    /** Lets readers have the content while it arrives. There is none yet, so there is nobody to wake. */
    void arriving(final StagedBlob staged, final long length) {
        this.lock.lock();
        try {
            this.state = new Arriving(staged, length);
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Tells the readers that more of the content was written.
     *
     * @throws IOException
     *             if nobody has watched for more than the given number of bytes; nobody can join any more then
     */
    void advance(final int count, final long unwatchedLimit) throws IOException {
        this.lock.lock();
        try {
            this.changed.signalAll();
            this.unwatchedBytes += this.watchers == 0 ? count : 0;
            if (this.unwatchedBytes > unwatchedLimit) {
                this.joinable.remove(this.key, this);
                throw new IOException("Given up after " + this.unwatchedBytes + " bytes that nobody waited for");
            }
        } finally {
            this.lock.unlock();
        }
    }

    /** Ends the fill and tells everyone who waits for it. */
    void end(final FillState outcome) {
        this.lock.lock();
        try {
            this.joinable.remove(this.key, this);
            this.state = outcome;
            this.changed.signalAll();
        } finally {
            this.lock.unlock();
        }
    }

    /** Adds a request that holds a unit of the quota, which its watcher gives back. */
    Watcher watch(final Quota held) {
        this.lock.lock();
        try {
            final var watcher = new Watcher(held, !this.started);
            this.started = true;
            this.watchers++;
            this.unwatchedBytes = 0;
            return watcher;
        } finally {
            this.lock.unlock();
        }
    }

    /** How many threads are parked until the state changes. The caller holds the lock. */
    int waitingThreads() {
        return this.lock.getWaitQueueLength(this.changed);
    }

    /**
     * One request's interest in the fill, from joining it until its reader is closed. All that the request takes from
     * the limits is held here, so {@link #close} gives everything back at whatever point the request ends.
     */
    final class Watcher implements Closeable {

        private final boolean first;
        private Quota held;
        private boolean closed;

        private Watcher(final Quota held, final boolean first) {
            this.held = held;
            this.first = first;
        }

        /** Whether this is the fill's first watcher, whose request has to start it. */
        boolean isFirst() {
            return this.first;
        }

        Fill fill() {
            return Fill.this;
        }

        /**
         * Waits until clients may have a byte beyond the position, or all of the content.
         *
         * @throws FillException
         *             if the fill failed; a new exception for each call
         * @throws AsynchronousCloseException
         *             if this watcher is closed
         * @throws InterruptedIOException
         *             if the thread is interrupted while it waits; it stays interrupted
         */
        Content awaitBeyond(final long position) throws IOException {
            Fill.this.lock.lock();
            try {
                while (!this.closed) {
                    switch (Fill.this.state) {
                        case Published published -> {
                            return published;
                        }
                        case Arriving arriving when arriving.released() > position -> {
                            return arriving;
                        }
                        case Failed(final var cause) -> throw new FillException(
                                cause instanceof final FillException refusal ? refusal.reason() : Reason.FAILED,
                                "No content for " + Fill.this.key, cause);
                        case Arriving _ -> Fill.this.changed.await();
                        case Waiting _ -> Fill.this.changed.await();
                    }
                }
                throw new AsynchronousCloseException();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                final var interruption = new InterruptedIOException("Interrupted while waiting for " + Fill.this.key);
                interruption.initCause(e);
                throw interruption;
            } finally {
                Fill.this.lock.unlock();
            }
        }

        /** Gives back what this watcher holds in exchange for a unit of another quota; if that is full, keeps it. */
        void exchange(final Quota next) throws FillException {
            Fill.this.lock.lock();
            try {
                next.take();
                this.held.giveBack();
                this.held = next;
            } finally {
                Fill.this.lock.unlock();
            }
        }

        /** Starts reading as soon as there is something to read. The reader closes this watcher. */
        BlobReader read() throws IOException {
            final var content = this.awaitBeyond(0);
            return new BlobReader(this, content, this.open(content));
        }

        /** Opens the file. A failing fill deletes it before its failure shows, so the failure is worth waiting for. */
        private FileChannel open(final Content content) throws IOException {
            try {
                return content.open();
            } catch (final NoSuchFileException e) {
                this.awaitBeyond(content.length());
                throw e;
            }
        }

        /** Ends the interest and wakes a thread that waits here. Closing again has no effect. */
        @Override
        public void close() {
            Fill.this.lock.lock();
            try {
                if (!this.closed) {
                    this.closed = true;
                    this.held.giveBack();
                    Fill.this.watchers--;
                    Fill.this.changed.signalAll();
                }
            } finally {
                Fill.this.lock.unlock();
            }
        }
    }
}
