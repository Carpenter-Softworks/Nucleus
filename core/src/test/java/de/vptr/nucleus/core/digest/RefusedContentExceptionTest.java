package de.vptr.nucleus.core.digest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;

import org.junit.jupiter.api.Test;

class RefusedContentExceptionTest {

    @Test
    void keepsWhatWasFound() {
        final var found = new IOException("cut short");
        final var refusal = new RefusedContentException("a damaged archive", found);
        assertEquals("a damaged archive", refusal.getMessage());
        assertSame(found, refusal.getCause());
    }
}
