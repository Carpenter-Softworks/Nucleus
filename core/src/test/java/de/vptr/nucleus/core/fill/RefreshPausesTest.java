package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RefreshPausesTest {

    private static final long PAUSE = Duration.ofSeconds(30).toNanos();

    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 1);
    private final RefreshPauses pauses = new RefreshPauses(() -> {
        this.beforeTime.run();
        return this.nanos.get();
    });
    private Runnable beforeTime = () -> {
    };

    @Test
    void lettingOneTryBeginsTheNextPause() {
        assertTrue(this.pauses.mayRefresh("a"));
        this.pauses.unreachable("a");
        assertTrue(this.pauses.mayRefresh("b"), "another repository");
        this.nanos.addAndGet(PAUSE - 1);
        assertFalse(this.pauses.mayRefresh("a"));
        this.nanos.incrementAndGet();
        assertTrue(this.pauses.mayRefresh("a"));
        assertFalse(this.pauses.mayRefresh("a"));
        this.nanos.addAndGet(PAUSE);
        assertTrue(this.pauses.mayRefresh("a"), "a trial that never reported needs no release");
    }

    @Test
    void lookingAtThePauseClaimsNothing() {
        assertFalse(this.pauses.isPaused("a"));
        this.pauses.unreachable("a");
        assertTrue(this.pauses.isPaused("a"));
        assertFalse(this.pauses.isPaused("b"), "another repository");
        this.nanos.addAndGet(PAUSE - 1);
        assertTrue(this.pauses.isPaused("a"));
        this.nanos.incrementAndGet();
        assertFalse(this.pauses.isPaused("a"));
        assertTrue(this.pauses.mayRefresh("a"), "looking took no try");
        assertTrue(this.pauses.isPaused("a"));
    }

    @Test
    void anotherFailureDoesNotProlongThePause() {
        this.pauses.unreachable("a");
        this.nanos.addAndGet(PAUSE - 1);
        this.pauses.unreachable("a");
        this.nanos.incrementAndGet();
        assertTrue(this.pauses.mayRefresh("a"));
    }

    @Test
    void anAnswerEndsThePause() {
        this.pauses.unreachable("a");
        this.pauses.answered("a");
        assertTrue(this.pauses.mayRefresh("a"));
        assertTrue(this.pauses.mayRefresh("a"));
    }

    @Test
    void onlyOneOfTwoThatAskAtOnceTries() {
        this.pauses.unreachable("a");
        this.nanos.addAndGet(PAUSE);
        // Between the look at the pause and the claim.
        this.beforeTime = () -> {
            this.beforeTime = () -> {
            };
            assertTrue(this.pauses.mayRefresh("a"));
        };
        assertFalse(this.pauses.mayRefresh("a"));
    }
}
