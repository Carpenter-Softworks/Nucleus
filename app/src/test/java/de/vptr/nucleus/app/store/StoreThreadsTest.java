package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.spi.AbstractInterruptibleChannel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import de.vptr.nucleus.app.fill.LogCapture;

@Timeout(10)
class StoreThreadsTest {

    private static final String LEFT = "WARN Downloads did not end within 100 ms of the stop: the store can stay "
            + "locked until the process has ended";

    @Test
    void stopEndsTheFillsAndThenRefusesNewOnes() throws Exception {
        final var threads = new StoreThreads();
        final var running = new CountDownLatch(1);
        final var interrupted = new CompletableFuture<Boolean>();
        threads.execute(() -> {
            running.countDown();
            try {
                Thread.sleep(Duration.ofMinutes(1));
                interrupted.complete(false);
            } catch (final InterruptedException e) {
                interrupted.complete(true);
            }
        });
        running.await();
        try (var log = new LogCapture()) {
            threads.end();
            assertTrue(interrupted.getNow(false));
            assertTrue(threads.shut());
            assertEquals(List.of(), log.entries());
        }
        assertThrows(RejectedExecutionException.class, () -> threads.execute(() -> {
        }));
    }

    @Test
    void runningFillIsReportedAndNoneIsTakenAfterwards() {
        final var threads = new StoreThreads();
        final var end = new CompletableFuture<Void>();
        threads.execute(end::join);
        assertFalse(threads.shut());
        assertThrows(RejectedExecutionException.class, () -> threads.execute(() -> {
        }));
        end.complete(null);
    }

    @Test
    void stopGivesUpAtTheLimitWithOneWarning() throws Exception {
        final var threads = new StoreThreads(Duration.ofMillis(100));
        final var end = new CompletableFuture<Void>();
        // Two fills that ignore the interrupt: one warning stands for both.
        threads.execute(end::join);
        threads.execute(end::join);
        try (var log = new LogCapture()) {
            threads.end();
            assertEquals(List.of(LEFT), log.entries());
            assertFalse(threads.shut());
        } finally {
            end.complete(null);
        }
    }

    /** As with a thread inside {@code FileChannel.force}, whose interrupter waits for the fsync. */
    @Test
    void stopKeepsToTheLimitWhileAnInterruptBlocks() throws Exception {
        final var threads = new StoreThreads(Duration.ofMillis(100));
        final var channel = new SlowToClose();
        threads.execute(channel::await);
        assertTrue(channel.entered.await(5, TimeUnit.SECONDS));
        try (var log = new LogCapture()) {
            // Preemptively, since a test thread that is stuck in the close cannot be interrupted.
            assertTimeoutPreemptively(Duration.ofSeconds(5), threads::end);
            assertEquals(List.of(LEFT), log.entries());
            assertTrue(channel.closing.await(5, TimeUnit.SECONDS));
        } finally {
            channel.closed.complete(null);
        }
        assertInstanceOf(ClosedByInterruptException.class, channel.failure.get(5, TimeUnit.SECONDS));
    }

    /** A channel whose close, which an interrupt of the thread inside it causes, returns only when the test says. */
    private static final class SlowToClose extends AbstractInterruptibleChannel {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch closing = new CountDownLatch(1);
        private final CompletableFuture<Void> closed = new CompletableFuture<>();
        private final CompletableFuture<IOException> failure = new CompletableFuture<>();

        /** Blocks as an operation of this channel. */
        void await() {
            var completed = false;
            try {
                try {
                    this.begin();
                    this.entered.countDown();
                    this.closed.join();
                    completed = true;
                } finally {
                    this.end(completed);
                }
            } catch (final IOException e) {
                this.failure.complete(e);
            }
        }

        @Override
        protected void implCloseChannel() {
            this.closing.countDown();
            this.closed.join();
        }
    }
}
