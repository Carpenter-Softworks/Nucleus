package de.vptr.nucleus.core.parse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;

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
            final var refusal = assertThrows(RefusedDocumentException.class, stream::readAllBytes);
            assertEquals("A document larger than the 3 bytes allowed", refusal.getMessage());
        }
    }

    @Test
    void countsWhatIsSkipped() throws IOException {
        try (var stream = bounded(CONTENT.length - 1L)) {
            assertThrows(RefusedDocumentException.class, () -> stream.skipNBytes(CONTENT.length));
        }
    }

    @Test
    void closesTheContent() throws IOException {
        final var content = new CloseRecorder(CONTENT);
        new BoundedStream(content, 0, "A document").close();
        assertEquals(1, content.closed);
    }

    private static BoundedStream bounded(final long maxBytes) {
        return new BoundedStream(new ByteArrayInputStream(CONTENT), maxBytes, "A document");
    }
}
