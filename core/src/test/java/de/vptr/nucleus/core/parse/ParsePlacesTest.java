package de.vptr.nucleus.core.parse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** That a place is never lost. That no more readings run at once than there are places is tested with p2's look-ups. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ParsePlacesTest {

    @Test
    void freesItsPlaceAfterAnException() throws IOException {
        final var checked = new IOException("x");
        final var unchecked = new IllegalStateException("x");

        for (var i = 0; i <= ParsePlaces.COUNT; i++) {
            assertSame(checked, assertThrows(IOException.class, () -> ParsePlaces.run(() -> {
                throw checked;
            })));
            assertSame(unchecked, assertThrows(IllegalStateException.class, () -> ParsePlaces.run(() -> {
                throw unchecked;
            })));
        }
        assertEquals("read", ParsePlaces.run(() -> "read"));
    }
}
