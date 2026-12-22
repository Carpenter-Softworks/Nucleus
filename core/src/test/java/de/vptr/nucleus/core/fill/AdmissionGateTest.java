package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.vptr.nucleus.core.fill.FillException.Reason;

/**
 * Runs apart from JUnit's own thread because an interrupt, the default at the timeout, does not end a spinning test.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AdmissionGateTest {

    private static final Duration LONG = Duration.ofSeconds(Long.MAX_VALUE);

    private static AdmissionGate gate(final int fills, final int perClient, final int perUpstream,
            final Duration wait) {
        return new AdmissionGate(new FillLimits(fills, perClient, perUpstream, 1, 1, wait, Duration.ZERO, 0));
    }

    @ParameterizedTest
    @CsvSource({ "2, 9, 9, other, other", "9, 2, 9, client, other", "9, 9, 2, other, upstream" })
    void eachLimitRefusesOnItsOwn(final int fills, final int perClient, final int perUpstream, final String client,
            final String upstream) throws IOException {
        final var gate = gate(fills, perClient, perUpstream, Duration.ZERO);
        gate.enter("client", "upstream");
        gate.enter("client", "upstream");
        assertEquals(Reason.BUSY, assertThrows(FillException.class, () -> gate.enter(client, upstream)).reason());
        gate.leave("client", "upstream");
        gate.enter(client, upstream);
        assertThrows(FillException.class, () -> gate.enter(client, upstream));
    }

    @Test
    void refusalNamesWhatIsFull() throws IOException {
        final var gate = gate(3, 2, 9, Duration.ZERO);
        gate.enter("client", "a");
        gate.enter("client", "b");
        gate.enter("other", "b");
        assertEquals("No place for a fill within PT0S: 3 are running, 2 of them for client and 1 from a",
                assertThrows(FillException.class, () -> gate.enter("client", "a")).getMessage());
    }

    @Test
    void placeGoesToTheFirstWaiter() throws Exception {
        final var gate = gate(1, 1, 1, LONG);
        gate.enter("client", "upstream");
        final var first = new Waiter(gate, "first", "upstream");
        final var second = new Waiter(gate, "second", "upstream");
        gate.leave("client", "upstream");
        first.awaitAdmission();
        second.assertWaiting();
    }

    @Test
    void waiterWithoutRoomDoesNotHoldUpAnother() throws Exception {
        final var gate = gate(3, 1, 1, LONG);
        gate.enter("client", "a");
        gate.enter("other", "b");
        final var sameClient = new Waiter(gate, "client", "c");
        final var sameUpstream = new Waiter(gate, "another", "b");
        gate.leave("other", "b");
        sameUpstream.awaitAdmission();
        sameClient.assertWaiting();
    }

    /** Other fills wake the waiter all the time: were its wait to start over each time, it would never end. */
    @Test
    void waitEndsAfterItsFullLengthHoweverOftenItIsWoken() throws Exception {
        final var wait = Duration.ofMillis(20);
        final var gate = gate(9, 1, 9, wait);
        gate.enter("client", "upstream");
        final var start = System.nanoTime();
        final var waiter = new Waiter(gate, "client", "upstream");
        while (!waiter.admission.isDone()) {
            gate.enter("other", "upstream");
            gate.leave("other", "upstream");
        }
        assertEquals(Reason.BUSY, waiter.failure(FillException.class).reason());
        assertTrue(System.nanoTime() - start >= wait.toNanos());
    }

    @Test
    void interruptedWaiterStaysInterruptedAndTakesNoPlace() throws IOException {
        final var gate = gate(1, 1, 1, LONG);
        gate.enter("client", "upstream");
        Thread.currentThread().interrupt();
        assertThrows(InterruptedIOException.class, () -> gate.enter("other", "upstream"));
        assertTrue(Thread.interrupted());
        assertThrows(IllegalStateException.class, () -> gate.leave("other", "upstream"));
    }

    /** A client and an upstream that each hold a place do not make up a fill that does. */
    @Test
    void leaveNeedsMatchingEnter() throws IOException {
        final var gate = gate(2, 1, 1, Duration.ZERO);
        gate.enter("a", "x");
        gate.enter("b", "y");
        assertThrows(IllegalStateException.class, () -> gate.leave("a", "y"));
        assertThrows(IllegalStateException.class, () -> gate.leave("b", "x"));
        assertThrows(FillException.class, () -> gate.enter("c", "z"));
        gate.leave("a", "x");
        gate.leave("b", "y");
        assertThrows(IllegalStateException.class, () -> gate.leave("a", "x"));
        assertThrows(IllegalStateException.class, () -> gate.leave("b", "y"));
    }

    /** A virtual thread that is waiting for a place, or already done, once the constructor returns. */
    private static final class Waiter {

        private final FutureTask<Boolean> admission;
        private final Thread thread;

        Waiter(final AdmissionGate gate, final String client, final String upstream) {
            this.admission = new FutureTask<>(() -> {
                gate.enter(client, upstream);
                return true;
            });
            this.thread = Thread.ofVirtual().start(this.admission);
            while (this.thread.isAlive() && this.thread.getState() != Thread.State.TIMED_WAITING) {
                Thread.onSpinWait();
            }
        }

        void awaitAdmission() throws Exception {
            assertTrue(this.admission.get());
        }

        <T extends Throwable> T failure(final Class<T> type) {
            return assertInstanceOf(type, assertThrows(ExecutionException.class, this.admission::get).getCause());
        }

        /** Ends the wait: only a waiter without a place can be interrupted. */
        void assertWaiting() {
            this.thread.interrupt();
            this.failure(InterruptedIOException.class);
        }
    }
}
