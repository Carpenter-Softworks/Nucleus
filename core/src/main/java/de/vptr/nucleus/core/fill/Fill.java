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
import java.util.function.BooleanSupplier;

import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;

/**
 * What the requests for one resource share while it is filled: the {@link FillState}, how many of them are left, and
 * whether any of them ever wanted the content rather than its description alone. The fill's thread moves the state on,
 * except that a request's own thread ends the fill that the executor refuses, and the one for stored content. Each
 * request waits for the state through a {@link Watcher} of its own.
 *
 * <p>
 * One lock guards every fill of a {@link CacheFills} and the map of those that can be joined; the fill for stored
 * content, which nobody else can join, has a lock and a map of its own. A fill is given up in the same step that finds
 * it unwatched and takes it out of the map, so nobody joins one that is being given up. It also leaves the map in the
 * same step that ends it, so a request that comes after a failure starts a new fill. A fill whose content nobody ever
 * wanted leaves the map in the step that finds that, for the same reason.
 *
 * <p>
 * The {@link AdmissionGate} takes this lock while it holds its own, to give up a fill that waits for a place. So
 * nothing here calls the gate while it holds this lock.
 */
final class Fill {

    private final Resource resource;
    private final ReentrantLock lock;
    private final Map<Resource, Fill> joinable;
    private final Runnable unwatched;
    private final Condition changed;
    private FillState state = new Waiting();
    private boolean started;
    private int watchers;
    private boolean wanted;
    private long unwatchedBytes;
    /** How much of the arriving content was released when the watchers were last told. */
    private long signalled;

    /**
     * Sets up a fill that nobody watches yet.
     *
     * @param unwatched
     *            runs, without the lock, when the last watcher has left while the fill waits for a place
     */
    Fill(final Resource resource, final ReentrantLock lock, final Map<Resource, Fill> joinable,
            final Runnable unwatched) {
        this.resource = resource;
        this.lock = lock;
        this.joinable = joinable;
        this.unwatched = unwatched;
        this.changed = lock.newCondition();
    }

    ResourceKey key() {
        return this.resource.key();
    }

    /**
     * Lets readers have the content while it arrives. None of it is there yet, but a request for the description alone
     * has what it waits for.
     */
    void arriving(final Arriving content) {
        this.lock.lock();
        try {
            this.state = content;
            this.changed.signalAll();
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Tells the readers that more of the content was written, if that released any of it.
     *
     * @throws IOException
     *             if nobody watches the fill and either no request ever wanted the content or more than the given
     *             number of bytes came unwatched; nobody can join any more then
     */
    void advance(final int count, final long unwatchedLimit) throws IOException {
        this.lock.lock();
        try {
            final var released = this.state instanceof final Arriving arriving ? arriving.released() : 0;
            if (released > this.signalled) {
                this.signalled = released;
                this.changed.signalAll();
            }
            this.unwatchedBytes += this.watchers == 0 ? count : 0;
            final var needless = this.watchers == 0 && !this.wanted;
            if (needless || this.unwatchedBytes > unwatchedLimit) {
                this.joinable.remove(this.resource, this);
                throw needless ? new GivenUpException()
                        : new IOException("Given up after " + this.unwatchedBytes + " bytes that nobody waited for");
            }
        } finally {
            this.lock.unlock();
        }
    }

    /** Ends the fill and tells everyone who waits for it. */
    void end(final FillState outcome) {
        this.lock.lock();
        try {
            this.joinable.remove(this.resource, this);
            this.state = outcome;
            this.changed.signalAll();
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Takes a fill that nobody watches out of the map, so that nobody can join it any more, and tells whether it did.
     */
    boolean giveUpIfUnwatched() {
        return this.giveUpIf(() -> this.watchers == 0);
    }

    /**
     * Takes a fill whose content no request ever wanted out of the map, and tells whether it did. One that wanted it
     * counts even if it has left again.
     */
    boolean giveUpIfUnwanted() {
        return this.giveUpIf(() -> !this.wanted);
    }

    private boolean giveUpIf(final BooleanSupplier needless) {
        this.lock.lock();
        try {
            final var givenUp = needless.getAsBoolean();
            if (givenUp) {
                this.joinable.remove(this.resource, this);
            }
            return givenUp;
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Adds a request that holds a unit of the quota, which its watcher gives back.
     *
     * @param wantsContent
     *            whether the request wants the content, not its description alone
     */
    Watcher watch(final Quota held, final boolean wantsContent) {
        this.lock.lock();
        try {
            this.wanted |= wantsContent;
            final var watcher = new Watcher(held, !this.started);
            this.started = true;
            this.watchers++;
            return watcher;
        } finally {
            this.lock.unlock();
        }
    }

    /** For tests: how many threads are parked until the state changes. The caller holds the lock. */
    int waitingThreads() {
        return this.lock.getWaitQueueLength(this.changed);
    }

    /**
     * One request's interest in the fill, from joining it until its reader is closed or it has its description. All
     * that the request takes from the limits is held here, so {@link #close} gives everything back at whatever point
     * the request ends.
     */
    final class Watcher implements Closeable {

        private final boolean first;
        private Quota held;
        private boolean closed;
        /** How many threads of this request are parked until the state changes: none or one. */
        private int parked;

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
         * Waits until clients may have a byte beyond the position, or all of the content. For a position of -1 that is
         * as soon as the content can be described.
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
                                "No content for " + Fill.this.key(), cause);
                        case Arriving _ -> {
                            // Nothing new to hand out.
                        }
                        // Not in one case with the above: the formatter and Checkstyle disagree on its comma.
                        case Waiting _ -> {
                            // Nothing to hand out at all.
                        }
                    }
                    this.parked++;
                    try {
                        Fill.this.changed.await();
                    } finally {
                        this.parked--;
                    }
                }
                throw new AsynchronousCloseException();
            } catch (final InterruptedException e) {
                throw AdmissionGate.interrupted("Interrupted while waiting for a fill", e);
            } finally {
                Fill.this.lock.unlock();
            }
        }

        /**
         * Gives back what this watcher holds in exchange for a unit of another quota; if that is full, keeps it. With
         * the unit for a reader, the bytes that nobody waited for are counted anew.
         *
         * @throws AsynchronousCloseException
         *             if this watcher is closed, which holds nothing then
         */
        void exchange(final Quota next) throws IOException {
            Fill.this.lock.lock();
            try {
                if (this.closed) {
                    throw new AsynchronousCloseException();
                }
                next.take();
                this.held.giveBack();
                this.held = next;
                Fill.this.unwatchedBytes = 0;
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
                this.awaitBeyond(content.description().length());
                throw e;
            }
        }

        /** Ends the interest and wakes a thread that waits here. Closing again has no effect. */
        @Override
        public void close() {
            var last = false;
            Fill.this.lock.lock();
            try {
                if (!this.closed) {
                    this.closed = true;
                    this.held.giveBack();
                    last = --Fill.this.watchers == 0 && Fill.this.state instanceof Waiting;
                    if (this.parked > 0) {
                        // All of them: a single signal could wake another request instead.
                        Fill.this.changed.signalAll();
                    }
                }
            } finally {
                Fill.this.lock.unlock();
            }
            if (last) {
                Fill.this.unwatched.run();
            }
        }
    }
}
