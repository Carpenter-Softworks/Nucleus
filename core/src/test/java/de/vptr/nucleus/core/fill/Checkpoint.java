package de.vptr.nucleus.core.fill;

import java.util.concurrent.CountDownLatch;

/** Stops a thread at a chosen point until the test lets it go on. */
final class Checkpoint implements HookedIndex.Hook {

    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch opened = new CountDownLatch(1);

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void run() {
        this.arrived.countDown();
        await(this.opened);
    }

    void awaitArrival() {
        await(this.arrived);
    }

    void open() {
        this.opened.countDown();
    }
}
