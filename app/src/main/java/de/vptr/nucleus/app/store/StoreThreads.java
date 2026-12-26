package de.vptr.nucleus.app.store;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.jboss.logging.Logger;

import io.quarkus.runtime.Shutdown;

/**
 * The threads that fills run on, which are all that writes into the store once it is open. A stop interrupts them and
 * waits a limited time for them, and {@link StoreProducer} frees the store's lock only if none is left. Not an
 * {@code Executor}, since a bean of that type could take the place of one of Quarkus's.
 */
@Singleton
public final class StoreThreads {

    private static final Logger LOG = Logger.getLogger(StoreThreads.class);
    private static final Duration LIMIT = Duration.ofSeconds(5);

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Duration limit;

    @Inject
    StoreThreads() {
        this(LIMIT);
    }

    /** With a limit that a test can wait for. */
    StoreThreads(final Duration limit) {
        this.limit = limit;
    }

    /**
     * Runs a fill on a new virtual thread.
     *
     * @throws RejectedExecutionException
     *             once a stop has begun
     */
    public void execute(final Runnable fill) {
        this.threads.execute(fill);
    }

    /** Takes no more fills, interrupts the running ones and waits for them, at most for the limit. */
    @Shutdown
    void end() throws InterruptedException {
        this.threads.shutdown();
        // On a thread of its own that nothing waits for: an interrupt of a thread inside FileChannel.force returns only
        // after that fsync, and the fills behind it get theirs only then. A platform thread, since fills that never
        // pause could keep a virtual one from running.
        Thread.ofPlatform().daemon().name("stop-fills").start(this.threads::shutdownNow);
        if (!this.threads.awaitTermination(this.limit.toNanos(), TimeUnit.NANOSECONDS)) {
            LOG.warnf("Downloads did not end within %s ms of the stop: the store can stay locked until the process has "
                    + "ended", this.limit.toMillis());
        }
    }

    /** Takes no more fills, and returns whether no thread is left, which then stays so. */
    boolean shut() {
        this.threads.shutdown();
        return this.threads.isTerminated();
    }
}
