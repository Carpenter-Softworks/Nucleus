package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import de.vptr.nucleus.core.config.Downloads;

/**
 * Keeps the number of running fills within the {@link FillLimits}, in total, per client and per upstream. Safe for
 * concurrent use.
 *
 * <p>
 * A client may go beyond its share while few fills run. A client below its share needs no priority for that: with the
 * {@link Downloads#DEFAULTS}, a place beyond a share leaves room in all and at every upstream. No running fill is
 * interrupted for another client.
 *
 * <p>
 * Every {@link #leave} wakes all waiters, in the order they came, and the first with room for its client and upstream
 * takes the place; one that lacks room is passed over and delays nobody. The order is not guaranteed: a fill arriving
 * at that moment can be faster. That is enough because no fill waits longer than {@link FillLimits#admissionWait}, so
 * one that is overtaken again and again is refused, not stuck.
 *
 * <p>
 * A fill that waits can be given up, which the gate asks while it holds its lock; the answer takes the lock of the
 * fills. So the order is this lock first, then that one, and {@link #wake} must not be called while that one is held.
 */
final class AdmissionGate {

    private static final String INTERRUPTED = "Interrupted before the fill had a place";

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
     * @param givenUp
     *            asked before and after each wait, never if there is a place at once: whether the fill is given up,
     *            because nobody waits for it any more. Whoever makes it so calls {@link #wake} afterwards
     * @throws FillException
     *             with {@link FillException.Reason#BUSY} if there was no place within the admission wait
     * @throws GivenUpException
     *             if the fill is given up
     * @throws InterruptedIOException
     *             if the thread is interrupted before it has the place, also if it came interrupted; it stays
     *             interrupted
     */
    void enter(final String client, final String upstream, final BooleanSupplier givenUp) throws IOException {
        var nanos = TimeUnit.NANOSECONDS.convert(this.limits.admissionWait());
        this.lock.lock();
        try {
            while (this.isFull(client, upstream)) {
                checkWanted(givenUp);
                if (nanos <= 0) {
                    throw new FillException("No place for a fill within " + this.limits.admissionWait() + ": "
                            + this.taken.size() + " are running, " + this.count(Place::client, client) + " of them for "
                            + client + " and " + this.count(Place::upstream, upstream) + " from " + upstream);
                }
                nanos = this.left.awaitNanos(nanos);
                checkWanted(givenUp);
            }
            // A wait need not tell: one that is woken and interrupted together can return as woken, and with a place at
            // once there is none.
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException(INTERRUPTED);
            }
            this.taken.add(new Place(client, upstream));
        } catch (final InterruptedException e) {
            throw interrupted(INTERRUPTED, e);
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

    /** The number of places taken, without the fills that wait for one. */
    int running() {
        this.lock.lock();
        try {
            return this.taken.size();
        } finally {
            this.lock.unlock();
        }
    }

    /** Makes every waiting fill ask again whether it is given up. */
    void wake() {
        this.lock.lock();
        try {
            this.left.signalAll();
        } finally {
            this.lock.unlock();
        }
    }

    /** Sets the thread's interrupt flag again and returns what to throw for it. */
    static InterruptedIOException interrupted(final String message, final InterruptedException cause) {
        Thread.currentThread().interrupt();
        final var interruption = new InterruptedIOException(message);
        interruption.initCause(cause);
        return interruption;
    }

    private static void checkWanted(final BooleanSupplier givenUp) throws GivenUpException {
        if (givenUp.getAsBoolean()) {
            throw new GivenUpException();
        }
    }

    private boolean isFull(final String client, final String upstream) {
        return this.taken.size() >= this.limits.fills()
                || (this.taken.size() >= this.limits.fillsPerClientWhenIdle()
                        && this.count(Place::client, client) >= this.limits.fillsPerClient())
                || this.count(Place::upstream, upstream) >= this.limits.fillsPerUpstream();
    }

    private long count(final Function<Place, String> part, final String value) {
        return this.taken.stream().map(part).filter(value::equals).count();
    }

    private record Place(String client, String upstream) {
    }
}
