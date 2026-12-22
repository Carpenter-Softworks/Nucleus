package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Keeps the number of running fills within the {@link FillLimits}, in total, per client and per upstream. Safe for
 * concurrent use.
 *
 * <p>
 * Every {@link #leave} wakes all waiters, in the order they came, and the first with room for its client and upstream
 * takes the place; one that lacks room is passed over and delays nobody. The order is not guaranteed: a fill arriving
 * at that moment can be faster. That is enough because no fill waits longer than {@link FillLimits#admissionWait}, so
 * one that is overtaken again and again is refused, not stuck.
 */
final class AdmissionGate {

    private final FillLimits limits;
    private final Lock lock = new ReentrantLock();
    private final Condition left = this.lock.newCondition();
    /** One element per running fill, so a client or upstream without any leaves no trace. */
    private final List<Place> taken = new ArrayList<>();

    AdmissionGate(final FillLimits limits) {
        this.limits = limits;
    }

    /**
     * Takes a place for a fill, waiting while there is none. After a normal return, and only then, the caller must
     * {@link #leave} with the same arguments.
     *
     * @throws FillException
     *             with {@link FillException.Reason#BUSY} if there was no place within the admission wait
     * @throws InterruptedIOException
     *             if the thread is interrupted while it waits; it stays interrupted
     */
    void enter(final String client, final String upstream) throws IOException {
        var nanos = TimeUnit.NANOSECONDS.convert(this.limits.admissionWait());
        this.lock.lock();
        try {
            while (this.isFull(client, upstream)) {
                if (nanos <= 0) {
                    throw new FillException("No place for a fill within " + this.limits.admissionWait() + ": "
                            + this.taken.size() + " are running, " + this.count(Place::client, client) + " of them for "
                            + client + " and " + this.count(Place::upstream, upstream) + " from " + upstream);
                }
                nanos = this.left.awaitNanos(nanos);
            }
            this.taken.add(new Place(client, upstream));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            final var interruption = new InterruptedIOException("Interrupted while waiting for a place for a fill");
            interruption.initCause(e);
            throw interruption;
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Gives back the place that {@link #enter} took with the same arguments.
     *
     * @throws IllegalStateException
     *             if there is no such place; nothing changes then
     */
    void leave(final String client, final String upstream) {
        this.lock.lock();
        try {
            if (!this.taken.remove(new Place(client, upstream))) {
                throw new IllegalStateException("No fill for " + client + " from " + upstream + " holds a place");
            }
            this.left.signalAll();
        } finally {
            this.lock.unlock();
        }
    }

    private boolean isFull(final String client, final String upstream) {
        return this.taken.size() >= this.limits.fills()
                || this.count(Place::client, client) >= this.limits.fillsPerClient()
                || this.count(Place::upstream, upstream) >= this.limits.fillsPerUpstream();
    }

    private long count(final Function<Place, String> part, final String value) {
        return this.taken.stream().map(part).filter(value::equals).count();
    }

    private record Place(String client, String upstream) {
    }
}
