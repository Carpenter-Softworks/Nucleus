package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.upstream.UpstreamChecks.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** That a place is never lost. That no more readings run at once than there are places is tested with p2's look-ups. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ParsePlacesTest {

    private static final int COUNT = 3;

    private final ParsePlaces places = new ParsePlaces(COUNT);

    @Test
    void freesItsPlaceAfterAnException() throws IOException {
        final var checked = new IOException("x");
        final var unchecked = new IllegalStateException("x");

        for (var i = 0; i <= COUNT; i++) {
            assertSame(checked, assertThrows(IOException.class, () -> this.places.run(() -> {
                throw checked;
            })));
            assertSame(unchecked, assertThrows(IllegalStateException.class, () -> this.places.run(() -> {
                throw unchecked;
            })));
        }
        assertEquals("read", this.places.run(() -> "read"));
    }

    /** Takes a place on a thread of its own and holds it until the release. */
    private Thread holding(final CountDownLatch held, final CountDownLatch release) {
        return Thread.ofVirtual().start(new FutureTask<>(() -> this.places.run(() -> {
            held.countDown();
            await(() -> release.getCount() == 0);
            return "held";
        })));
    }

    @Test
    void endsTheWaitAtAnInterruptAndKeepsTheNumberOfPlaces() throws Exception {
        final var release = new CountDownLatch(1);
        final var held = new CountDownLatch(COUNT);
        final var holders = Stream.generate(() -> this.holding(held, release)).limit(COUNT).toList();
        try {
            assertTrue(held.await(10, TimeUnit.SECONDS));
            final var waiting = new FutureTask<>(() -> {
                final var thrown = assertThrows(InterruptedIOException.class, () -> this.places.run(Assertions::fail));
                assertTrue(Thread.currentThread().isInterrupted());
                return thrown;
            });
            final var waiter = Thread.ofVirtual().start(waiting);
            await(() -> waiter.getState() == Thread.State.WAITING);

            waiter.interrupt();

            assertInstanceOf(InterruptedException.class, waiting.get(10, TimeUnit.SECONDS).getCause());
        } finally {
            release.countDown();
        }
        for (final var holder : holders) {
            holder.join();
        }
        // Every place can be taken again at once, and no more than those.
        final var again = new CountDownLatch(COUNT);
        final var end = new CountDownLatch(1);
        final var others = Stream.generate(() -> this.holding(again, end)).limit(COUNT).toList();
        try {
            assertTrue(again.await(10, TimeUnit.SECONDS));
            final var more = this.holding(new CountDownLatch(1), end);
            await(() -> more.getState() == Thread.State.WAITING);
        } finally {
            end.countDown();
        }
        for (final var other : others) {
            other.join();
        }
    }
}
