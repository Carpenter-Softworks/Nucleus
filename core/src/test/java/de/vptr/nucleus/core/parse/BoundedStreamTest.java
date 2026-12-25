package de.vptr.nucleus.core.parse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

class BoundedStreamTest {

    /** The last one is negative as a byte, which must not look like the end. */
    private static final byte[] CONTENT = { 1, 2, 3, -1 };

    @Test
    void passesContentOfExactlyTheLimit() throws IOException {
        try (var stream = bounded(CONTENT.length)) {
            assertArrayEquals(CONTENT, stream.readAllBytes());
        }
        try (var stream = bounded(CONTENT.length)) {
            stream.skipNBytes(CONTENT.length - 1L);
            assertEquals(255, stream.read());
            assertEquals(-1, stream.read());
        }
    }

    @Test
    void refusesOneByteMore() throws IOException {
        try (var stream = bounded(CONTENT.length - 1L)) {
            assertEquals("Larger than the 3 bytes allowed",
                    assertThrows(IOException.class, stream::readAllBytes).getMessage());
        }
    }

    @Test
    void countsWhatIsSkipped() throws IOException {
        try (var stream = bounded(CONTENT.length - 1L)) {
            assertThrows(IOException.class, () -> stream.skipNBytes(CONTENT.length));
        }
    }

    @Test
    void closesTheContent() throws IOException {
        final var closed = new AtomicBoolean();
        new BoundedStream(new ByteArrayInputStream(CONTENT) {
            @Override
            public void close() {
                closed.set(true);
            }
        }, 0).close();
        assertTrue(closed.get());
    }

    private static BoundedStream bounded(final long maxBytes) {
        return new BoundedStream(new ByteArrayInputStream(CONTENT), maxBytes);
    }
}
