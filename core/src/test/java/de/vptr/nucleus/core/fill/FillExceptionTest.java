package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.fill.FillException.Reason;

class FillExceptionTest {

    @Test
    void refusalIsBusy() {
        final var refusal = new FillException("full");
        assertEquals(Reason.BUSY, refusal.reason());
        assertEquals("full", refusal.getMessage());
    }

    @Test
    void missingContentIsNotFound() {
        final var missing = FillException.notFound("404");
        assertEquals(Reason.NOT_FOUND, missing.reason());
        assertEquals("404", missing.getMessage());
    }

    @Test
    void sharedFailureKeepsItsReasonAndCause() {
        final var cause = new IOException("reset");
        final var failure = new FillException(Reason.FAILED, "a/b.jar", cause);
        assertEquals(Reason.FAILED, failure.reason());
        assertSame(cause, failure.getCause());
        assertEquals(Reason.BUSY, new FillException(Reason.BUSY, "a/b.jar", failure).reason());
    }
}
