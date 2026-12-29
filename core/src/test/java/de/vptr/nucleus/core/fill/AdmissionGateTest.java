package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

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
        return gate(fills, perClient, perClient, perUpstream, wait);
    }

    private static AdmissionGate gate(final int fills, final int perClient, final int whenIdle, final int perUpstream,
            final Duration wait) {
        return new AdmissionGate(
                new FillLimits(fills, perClient, whenIdle, perUpstream, 1, 1, wait, Duration.ZERO, 0, Duration.ZERO));
    }

    /** What the gate is told of a fill that somebody waits for. */
    private static boolean givenUp() {
        return false;
    }

    @ParameterizedTest
    @CsvSource({ "2, 9, 9, other, other", "9, 2, 9, client, other", "9, 9, 2, other, upstream" })
    void eachLimitRefusesOnItsOwn(final int fills, final int perClient, final int perUpstream, final String client,
            final String upstream) throws IOException {
        final var gate = gate(fills, perClient, perUpstream, Duration.ZERO);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        assertEquals(Reason.BUSY,
                assertThrows(FillException.class, () -> gate.enter(client, upstream, AdmissionGateTest::givenUp))
                        .reason());
        gate.leave("client", "upstream");
        gate.enter(client, upstream, AdmissionGateTest::givenUp);
        assertThrows(FillException.class, () -> gate.enter(client, upstream, AdmissionGateTest::givenUp));
    }

    @Test
    void clientGoesBeyondItsShareOnlyWhileFewFillsRun() throws IOException {
        final var gate = gate(9, 2, 3, 9, Duration.ZERO);
        gate.enter("client", "a", AdmissionGateTest::givenUp);
        gate.enter("client", "b", AdmissionGateTest::givenUp);
        gate.enter("client", "c", AdmissionGateTest::givenUp);
        assertThrows(FillException.class, () -> gate.enter("client", "d", AdmissionGateTest::givenUp));
        gate.enter("other", "a", AdmissionGateTest::givenUp);
        gate.enter("other", "b", AdmissionGateTest::givenUp);
        assertThrows(FillException.class, () -> gate.enter("other", "c", AdmissionGateTest::givenUp));
        gate.leave("client", "a");
        gate.leave("other", "a");
        assertThrows(FillException.class, () -> gate.enter("client", "d", AdmissionGateTest::givenUp));
        gate.leave("other", "b");
        assertDoesNotThrow(() -> gate.enter("client", "d", AdmissionGateTest::givenUp));
    }

    /** So a client that asks for many files at once keeps all its places while nobody else needs one. */
    @Test
    void waiterBeyondItsShareTakesThePlaceThatBecomesFree() throws Exception {
        final var gate = gate(9, 2, 3, 9, LONG);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        final var waiter = new Waiter(gate, "client", "upstream");
        gate.leave("client", "upstream");
        waiter.awaitAdmission();
        assertEquals(3, gate.running());
    }

    @Test
    void clientKeepsItsShareWhereTheIdleLimitIsLower() throws IOException {
        final var gate = gate(9, 3, 1, 9, Duration.ZERO);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        assertThrows(FillException.class, () -> gate.enter("client", "upstream", AdmissionGateTest::givenUp));
    }

    @Test
    void placeGoesToWaiterBelowItsShareBeforeAnEarlierOneBeyondIt() throws Exception {
        final var gate = gate(9, 2, 3, 4, LONG);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        gate.enter("other", "upstream", AdmissionGateTest::givenUp);
        final var beyondShare = new Waiter(gate, "client", "upstream");
        final var belowShare = new Waiter(gate, "another", "upstream");
        gate.leave("client", "upstream");
        belowShare.awaitAdmission();
        beyondShare.assertWaiting();
    }

    @Test
    void refusalNamesWhatIsFull() throws IOException {
        final var gate = gate(3, 2, 9, Duration.ZERO);
        gate.enter("client", "a", AdmissionGateTest::givenUp);
        gate.enter("client", "b", AdmissionGateTest::givenUp);
        gate.enter("other", "b", AdmissionGateTest::givenUp);
        assertEquals("No place for a fill within PT0S: 3 are running, 2 of them for client and 1 from a",
                assertThrows(FillException.class, () -> gate.enter("client", "a", AdmissionGateTest::givenUp))
                        .getMessage());
    }

    @Test
    void countsThePlacesTaken() throws IOException {
        final var gate = gate(2, 2, 2, Duration.ZERO);
        assertEquals(0, gate.running());
        gate.enter("client", "a", AdmissionGateTest::givenUp);
        gate.enter("client", "b", AdmissionGateTest::givenUp);
        assertThrows(FillException.class, () -> gate.enter("other", "c", AdmissionGateTest::givenUp));
        assertEquals(2, gate.running());
        gate.leave("client", "a");
        assertEquals(1, gate.running());
    }

    @Test
    void placeGoesToTheFirstWaiter() throws Exception {
        final var gate = gate(1, 1, 1, LONG);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        final var first = new Waiter(gate, "first", "upstream");
        final var second = new Waiter(gate, "second", "upstream");
        gate.leave("client", "upstream");
        first.awaitAdmission();
        second.assertWaiting();
    }

    @Test
    void waiterWithoutRoomDoesNotHoldUpAnother() throws Exception {
        final var gate = gate(3, 1, 1, LONG);
        gate.enter("client", "a", AdmissionGateTest::givenUp);
        gate.enter("other", "b", AdmissionGateTest::givenUp);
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
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        final var start = System.nanoTime();
        final var waiter = new Waiter(gate, "client", "upstream");
        while (!waiter.admission.isDone()) {
            gate.enter("other", "upstream", AdmissionGateTest::givenUp);
            gate.leave("other", "upstream");
        }
        assertEquals(Reason.BUSY, waiter.failure(FillException.class).reason());
        assertTrue(System.nanoTime() - start >= wait.toNanos());
    }

    /** The place becomes free just as the fill is given up, and before the gate is told to wake it. */
    @Test
    void waiterGivenUpTakesNoPlaceThatBecomesFree() throws Exception {
        final var gate = gate(1, 1, 1, LONG);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        final var givenUp = new AtomicBoolean();
        final var waiter = new Waiter(gate, "other", "upstream", givenUp::get);
        givenUp.set(true);
        gate.leave("client", "upstream");
        waiter.failure(GivenUpException.class);
        assertDoesNotThrow(() -> gate.enter("client", "upstream", AdmissionGateTest::givenUp));
    }

    /** Whoever gave it up woke the gate before it was there. */
    @Test
    void fillGivenUpBeforeItHasToWaitDoesNotWait() throws IOException {
        final var gate = gate(1, 1, 1, LONG);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        assertThrows(GivenUpException.class, () -> gate.enter("other", "upstream", () -> true));
    }

    /** Only a fill that has to wait is given up. */
    @Test
    void fillThatFindsPlaceAtOnceTakesItAlthoughGivenUp() throws IOException {
        final var gate = gate(1, 1, 1, LONG);
        assertDoesNotThrow(() -> gate.enter("client", "upstream", () -> true));
        gate.leave("client", "upstream");
    }

    @Test
    void interruptedWaiterStaysInterruptedAndTakesNoPlace() throws IOException {
        final var gate = gate(1, 1, 1, LONG);
        gate.enter("client", "upstream", AdmissionGateTest::givenUp);
        Thread.currentThread().interrupt();
        assertThrows(InterruptedIOException.class, () -> gate.enter("other", "upstream", AdmissionGateTest::givenUp));
        assertTrue(Thread.interrupted());
        assertThrows(IllegalStateException.class, () -> gate.leave("other", "upstream"));
    }

    /** No wait would tell it of the interrupt, and a wait that is woken and interrupted together need not. */
    @Test
    void interruptedFillTakesNoPlaceThatIsFree() {
        final var gate = gate(1, 1, 1, LONG);
        Thread.currentThread().interrupt();
        assertThrows(InterruptedIOException.class, () -> gate.enter("client", "upstream", AdmissionGateTest::givenUp));
        assertTrue(Thread.interrupted());
        assertThrows(IllegalStateException.class, () -> gate.leave("client", "upstream"));
    }

    /** A client and an upstream that each hold a place do not make up a fill that does. */
    @Test
    void leaveNeedsMatchingEnter() throws IOException {
        final var gate = gate(2, 1, 1, Duration.ZERO);
        gate.enter("a", "x", AdmissionGateTest::givenUp);
        gate.enter("b", "y", AdmissionGateTest::givenUp);
        assertThrows(IllegalStateException.class, () -> gate.leave("a", "y"));
        assertThrows(IllegalStateException.class, () -> gate.leave("b", "x"));
        assertThrows(FillException.class, () -> gate.enter("c", "z", AdmissionGateTest::givenUp));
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
            this(gate, client, upstream, AdmissionGateTest::givenUp);
        }

        Waiter(final AdmissionGate gate, final String client, final String upstream, final BooleanSupplier givenUp) {
            this.admission = new FutureTask<>(() -> {
                gate.enter(client, upstream, givenUp);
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

        /** Ends the wait: only a waiter without a place can be interrupted, and only a wait gives this cause. */
        void assertWaiting() {
            this.thread.interrupt();
            assertInstanceOf(InterruptedException.class, this.failure(InterruptedIOException.class).getCause());
        }
    }
}
