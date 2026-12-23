package de.vptr.nucleus.core.fill;

import java.util.concurrent.Semaphore;

/** Counts the requests in one stage and refuses those beyond a limit. Safe for concurrent use. */
final class Quota {

    private final String stage;
    private final int limit;
    private final Semaphore free;

    Quota(final String stage, final int limit) {
        this.stage = stage;
        this.limit = limit;
        this.free = new Semaphore(limit);
    }

    /**
     * Takes one unit, for the caller to {@link #giveBack}.
     *
     * @throws FillException
     *             with {@link FillException.Reason#BUSY} if all are taken
     */
    void take() throws FillException {
        if (!this.free.tryAcquire()) {
            throw new FillException("All " + this.limit + " " + this.stage + " are taken");
        }
    }

    void giveBack() {
        this.free.release();
    }

    /** For tests. */
    int taken() {
        return this.limit - this.free.availablePermits();
    }
}
