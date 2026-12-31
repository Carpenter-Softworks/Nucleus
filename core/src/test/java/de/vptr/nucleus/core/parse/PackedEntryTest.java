package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.ParsersTest.failing;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.SequenceInputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;
import java.util.Random;
import java.util.TimeZone;
import java.util.jar.JarInputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.RefusedContentException;

class PackedEntryTest {

    private static final String NAME = "content.xml";

    /** Around the size of a block, several blocks, and more than the deflater holds back. */
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 8191, 8192, 8193, 40_000, 300_000 })
    void packsOneEntry(final int size) throws IOException {
        final var content = random(size);
        final var packed = packed(new ByteArrayInputStream(content));
        try (var jar = new JarInputStream(new ByteArrayInputStream(packed))) {
            final var entry = jar.getNextJarEntry();
            assertEquals(NAME, entry.getName());
            assertEquals(LocalDateTime.of(2000, 1, 1, 0, 0), entry.getTimeLocal());
            assertNull(entry.getExtra());
            assertNull(entry.getComment());
            assertArrayEquals(content, jar.readAllBytes());
            assertNull(jar.getNextJarEntry());
        }
        try (var archive = new ArchiveReader(new ByteArrayInputStream(packed))) {
            assertEquals(Optional.of(NAME), archive.next());
            assertArrayEquals(content, archive.content().readAllBytes());
            assertEquals(Optional.empty(), archive.next());
        }
        try (var entry = new UnpackedEntry(new PackedEntry(NAME, new ByteArrayInputStream(content), 1 << 20), NAME)) {
            assertArrayEquals(content, entry.readAllBytes());
        }
    }

    @Test
    void givesEqualBytesInEveryTimeZone() throws IOException {
        // 26 hours apart, so that their dates differ at any time.
        final var east = "Etc/GMT-14";
        final var west = "Etc/GMT+12";
        assertNotEquals(LocalDate.now(ZoneId.of(east)), LocalDate.now(ZoneId.of(west)));
        final var before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(east));
            final var first = packed(new ByteArrayInputStream(random(100)));
            TimeZone.setDefault(TimeZone.getTimeZone(west));
            assertArrayEquals(first, packed(new ByteArrayInputStream(random(100))));
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    void givesEqualBytesHoweverTheContentIsSplit() throws IOException {
        final var content = random(40_000);
        final var trickling = new FilterInputStream(new ByteArrayInputStream(content)) {
            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                return super.read(buffer, offset, Math.min(length, 1));
            }
        };
        assertArrayEquals(packed(new ByteArrayInputStream(content)), packed(trickling));
    }

    /** Small content leaves the stream in one piece, large content in several. */
    @ParameterizedTest
    @ValueSource(ints = { 10, 100_000 })
    void givesOutAsManyBytesAsAllowedAndNoMore(final int size) throws IOException {
        final var content = random(size);
        final var expected = packed(new ByteArrayInputStream(content));
        try (var packed = new PackedEntry(NAME, new ByteArrayInputStream(content), expected.length)) {
            assertArrayEquals(expected, packed.readAllBytes());
        }
        final var limit = expected.length - 1;
        try (var packed = new PackedEntry(NAME, new ByteArrayInputStream(content), limit)) {
            final var out = new ByteArrayOutputStream();
            final var failure = assertThrows(RefusedContentException.class, () -> packed.transferTo(out));
            assertEquals("The packed archive is larger than allowed", failure.getMessage());
            assertEquals(RefusedContentException.class, failure.getClass());
            assertTrue(out.size() <= limit, () -> "gave out " + out.size());
            assertFailed(packed);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 40_000 })
    void passesOnTheFailureOfTheContent(final int before) throws IOException {
        final var failure = new InterruptedIOException("Interrupted");
        final var content = new SequenceInputStream(new ByteArrayInputStream(random(before)), failing(failure));
        try (var packed = new PackedEntry(NAME, content, 1 << 20)) {
            assertSame(failure, assertThrows(IOException.class, packed::readAllBytes));
            assertFailed(packed);
        }
    }

    @Test
    void readsNothingBeforeItIsRead() throws IOException {
        final var content = new CloseRecorder(random(10));
        final var packed = new PackedEntry(NAME, content, 1 << 20);
        packed.close();
        packed.close();
        assertEquals(10, content.available());
        assertEquals(2, content.closed);
        assertFailed(packed);
    }

    @Test
    void closingEarlyClosesTheContentAndReadsNoMore() throws IOException {
        final var content = new CloseRecorder(random(100_000));
        final var packed = new PackedEntry(NAME, content, 1 << 20);
        assertEquals('P', packed.read());
        final var left = content.available();
        assertTrue(left > 0, () -> "left " + left);
        packed.close();
        packed.close();
        assertEquals(left, content.available());
        assertEquals(2, content.closed);
        assertFailed(packed);
    }

    @Test
    void readsByteByByteAsInBlocks() throws IOException {
        final var content = random(40_000);
        final var bytes = new ByteArrayOutputStream();
        try (var packed = new PackedEntry(NAME, new ByteArrayInputStream(content), 1 << 20)) {
            for (var next = packed.read(); next >= 0; next = packed.read()) {
                bytes.write(next);
            }
            assertEquals(-1, packed.read(new byte[10], 0, 10));
        }
        assertArrayEquals(packed(new ByteArrayInputStream(content)), bytes.toByteArray());
    }

    private static void assertFailed(final InputStream packed) {
        for (var i = 0; i < 2; i++) {
            assertEquals("The stream failed or was closed before",
                    assertThrows(IOException.class, packed::read).getMessage());
        }
    }

    /** Bytes that do not compress, the same every time. */
    private static byte[] random(final int size) {
        final var bytes = new byte[size];
        new Random(1).nextBytes(bytes);
        return bytes;
    }

    private static byte[] packed(final InputStream content) throws IOException {
        try (var packed = new PackedEntry(NAME, content, 1 << 20)) {
            return packed.readAllBytes();
        }
    }
}
