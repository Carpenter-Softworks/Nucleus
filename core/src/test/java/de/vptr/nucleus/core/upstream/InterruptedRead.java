package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InterruptedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.junit.jupiter.api.function.Executable;

/**
 * A read from an upstream on a thread of its own, for a test that interrupts it there: the interrupt has to end the
 * read as itself, and the thread has to stay interrupted.
 */
public final class InterruptedRead {

    private final CompletableFuture<Exception> failure = new CompletableFuture<>();
    private final AtomicBoolean interrupted = new AtomicBoolean();
    private final Thread thread;

    /** Starts the read, which the test expects to fail. */
    public InterruptedRead(final Executable read) {
        this.thread = Thread.ofVirtual().start(() -> {
            final var thrown = assertThrows(Exception.class, read);
            this.interrupted.set(Thread.currentThread().isInterrupted());
            this.failure.complete(thrown);
        });
    }

    /**
     * Waits until the reader's stack shows such a frame. Before that, an interrupt could end something else than the
     * test means, such as the wait for the head of an answer, which is the client's own to end. The timeout of the
     * test's class ends a wait for a reader that never gets there.
     */
    public void awaitFrame(final Predicate<StackTraceElement> frame) {
        while (this.thread.isAlive() && Stream.of(this.thread.getStackTrace()).noneMatch(frame)) {
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(1));
        }
    }

    /**
     * Interrupts the reader and checks what ends the read. The client's own limits for a read are 30 s and more, so
     * none of them is what ends it within the 5 s allowed here.
     */
    public void interrupt() {
        this.thread.interrupt();
        final var thrown = this.failure.orTimeout(5, TimeUnit.SECONDS).join();
        assertEquals(InterruptedIOException.class, thrown.getClass(), thrown.toString());
        assertTrue(this.interrupted.get());
    }
}
