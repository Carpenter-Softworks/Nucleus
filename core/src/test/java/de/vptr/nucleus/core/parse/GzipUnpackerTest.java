package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Gzips.gzip;
import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class GzipUnpackerTest {

    private static final byte[] HEADER = "\37\213\10\0\0\0\0\0\0\0".getBytes(ISO_8859_1);
    /** An empty stored block: five bytes of input that unpack to nothing. */
    private static final String EMPTY_BLOCK = "\0\0\0\377\377";
    /** The same, marked as the last block of the deflate data. */
    private static final String LAST_BLOCK = "\1\0\0\377\377";
    private static final String TOO_LARGE = "Larger than the " + GzipUnpacker.MAX_BYTES + " bytes allowed";

    /** The sizes go around that of the output buffer. */
    @ParameterizedTest
    @ValueSource(ints = { 1, 65_535, 65_536, 65_537, 131_072, 200_000 })
    void unpacksWhatGzipOutputStreamWrote(final int size) throws IOException {
        final var content = content(size);
        final var packed = gzip(content);
        assertArrayEquals(content, unpack(packed, packed.length));
        assertArrayEquals(content, unpack(packed, 1));
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 1000 })
    void unpacksAnEmptyMember(final int chunk) throws IOException {
        assertArrayEquals(new byte[0], unpack(gzip(new byte[0]), chunk));
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 1000, 1 << 20 })
    void unpacksStoredBlocks(final int chunk) throws IOException {
        final var content = content(200_000);
        final var packed = member(deflate(content, Deflater.NO_COMPRESSION), content);
        assertArrayEquals(content, unpack(packed, chunk));
    }

    @Test
    void passesExactlyTheUnpackedBytesAllowed() throws IOException {
        final var count = new AtomicLong();
        try (var unpacker = new GzipUnpacker((buffer, offset, length) -> count.addAndGet(length))) {
            final var checksum = writeZeros(unpacker);
            write(unpacker, "\3\0".getBytes(ISO_8859_1));
            write(unpacker, trailer(checksum, GzipUnpacker.MAX_BYTES));
            unpacker.finish();
        }
        assertEquals(GzipUnpacker.MAX_BYTES, count.get());
    }

    @Test
    void refusesOneUnpackedByteMore() throws IOException {
        final var count = new AtomicLong();
        try (var unpacker = new GzipUnpacker((buffer, offset, length) -> count.addAndGet(length))) {
            writeZeros(unpacker);
            // A stored block of one byte.
            final var more = "\0\1\0\376\377x".getBytes(ISO_8859_1);
            assertEquals(TOO_LARGE,
                    assertThrows(RefusedDocumentException.class, () -> write(unpacker, more)).getMessage());
            assertBroken(unpacker);
        }
        assertEquals(GzipUnpacker.MAX_BYTES, count.get());
    }

    @Test
    void passesExactlyThePackedBytesAllowed() throws IOException {
        try (var unpacker = discarding()) {
            write(unpacker, HEADER);
            writeEmptyBlocks(unpacker, GzipUnpacker.MAX_BYTES - HEADER.length - LAST_BLOCK.length() - 8);
            write(unpacker, LAST_BLOCK.getBytes(ISO_8859_1));
            write(unpacker, trailer(new CRC32(), 0));
            assertDoesNotThrow(unpacker::finish);
        }
    }

    @Test
    void refusesMoreInputThanAllowedThatUnpacksToNothing() throws IOException {
        try (var unpacker = discarding()) {
            write(unpacker, HEADER);
            writeEmptyBlocks(unpacker, GzipUnpacker.MAX_BYTES - HEADER.length);
            final var more = new byte[1];
            assertEquals(TOO_LARGE,
                    assertThrows(RefusedDocumentException.class, () -> write(unpacker, more)).getMessage());
            assertBroken(unpacker);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 5, 9, 10, 20, -8, -4, -1 })
    void refusesWhatIsCutOff(final int length) throws IOException {
        final var packed = gzip(content(1000));
        final var cut = Arrays.copyOf(packed, length < 0 ? packed.length + length : length);
        try (var unpacker = discarding()) {
            write(unpacker, cut);
            assertEquals("A GZIP that is cut off", assertThrows(ZipException.class, unpacker::finish).getMessage());
            assertBroken(unpacker);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void refusesWrongMagicNumberAndMethod(final int at) throws IOException {
        final var packed = gzip(content(10));
        packed[at]++;
        assertDamage("Not a GZIP of deflate data", packed);
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2, 4, 8, 16, 32, 64, 128 })
    void refusesEveryFlagAsNotRead(final int flag) throws IOException {
        final var packed = gzip(content(10));
        packed[3] = (byte) flag;
        try (var unpacker = discarding()) {
            final var refusal = assertThrows(RefusedDocumentException.class, () -> write(unpacker, packed));
            assertEquals("A GZIP header with optional fields, which are not read", refusal.getMessage());
            assertBroken(unpacker);
        }
    }

    @Test
    void refusesDamagedDeflateData() throws IOException {
        // The last block, of the type that is reserved.
        final var packed = member(new byte[] { 7, 0 }, new byte[0]);
        final var damage = assertDamage("Damaged deflate data in a GZIP", packed);
        // A parser's text is never passed on.
        assertNull(damage.getCause());
    }

    @Test
    void refusesWrongChecksum() throws IOException {
        final var packed = gzip(content(10));
        packed[packed.length - 8]++;
        assertDamage("A GZIP that does not fit its checksum", packed);
    }

    @Test
    void refusesWrongLength() throws IOException {
        final var packed = gzip(content(10));
        packed[packed.length - 4]++;
        assertDamage("A GZIP that does not fit its length", packed);
    }

    @Test
    void refusesOneByteAfterTheTrailer() throws IOException {
        final var packed = gzip(content(10));
        assertDamage("Data after the end of a GZIP", Arrays.copyOf(packed, packed.length + 1));
    }

    @Test
    void refusesSecondMember() throws IOException {
        final var packed = gzip(content(10));
        final var twice = Arrays.copyOf(packed, 2 * packed.length);
        System.arraycopy(packed, 0, twice, packed.length, packed.length);
        assertDamage("Data after the end of a GZIP", twice);
    }

    @Test
    void refusesMoreAfterTheEndWasReached() throws IOException {
        try (var unpacker = discarding()) {
            write(unpacker, gzip(content(10)));
            unpacker.finish();
            assertThrows(ZipException.class, () -> write(unpacker, new byte[1]));
            assertBroken(unpacker);
        }
    }

    @Test
    void staysRefusedAfterTheSinkFailed() throws IOException {
        final var packed = gzip(content(10));
        try (var unpacker = new GzipUnpacker((buffer, offset, length) -> {
            throw new IllegalStateException("no room");
        })) {
            assertThrows(IllegalStateException.class, () -> write(unpacker, packed));
            assertBroken(unpacker);
        }
    }

    @Test
    void finishesAndClosesMoreThanOnce() throws IOException {
        final var unpacker = discarding();
        write(unpacker, gzip(content(10)));
        unpacker.finish();
        unpacker.finish();
        unpacker.close();
        unpacker.close();
        assertBroken(unpacker);
    }

    /** Offset and length, against an array of 30 bytes. */
    @ParameterizedTest
    @CsvSource({ "0, -1", "1, 30", "31, 0" })
    void leavesTheUnpackerAsItWasAfterBadArguments(final int offset, final int length) throws IOException {
        final var packed = gzip(new byte[10]);
        final var bytes = new ByteArrayOutputStream();
        try (var unpacker = new GzipUnpacker(bytes::write)) {
            assertThrows(IndexOutOfBoundsException.class, () -> unpacker.write(new byte[30], offset, length));
            write(unpacker, packed);
            unpacker.finish();
        }
        assertArrayEquals(new byte[10], bytes.toByteArray());
    }

    /** After a refusal, and after closing, nothing more is taken. */
    private static void assertBroken(final GzipUnpacker unpacker) {
        final var refusal = "The input was refused or the reader closed";
        assertEquals(refusal, assertThrows(IOException.class, () -> write(unpacker, new byte[0])).getMessage());
        assertEquals(refusal, assertThrows(IOException.class, unpacker::finish).getMessage());
    }

    private static ZipException assertDamage(final String message, final byte[] packed) throws IOException {
        try (var unpacker = discarding()) {
            final var damage = assertThrows(ZipException.class, () -> write(unpacker, packed));
            assertEquals(message, damage.getMessage());
            assertBroken(unpacker);
            return damage;
        }
    }

    private static GzipUnpacker discarding() {
        return new GzipUnpacker((buffer, offset, length) -> {
        });
    }

    private static void write(final GzipUnpacker unpacker, final byte[] packed) throws IOException {
        unpacker.write(packed, 0, packed.length);
    }

    private static byte[] unpack(final byte[] packed, final int chunk) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var unpacker = new GzipUnpacker(bytes::write)) {
            for (var at = 0; at < packed.length; at += chunk) {
                unpacker.write(packed, at, Math.min(chunk, packed.length - at));
            }
            unpacker.finish();
        }
        return bytes.toByteArray();
    }

    /** Partly repeating, partly not, so that it is packed but not to next to nothing. */
    private static byte[] content(final int size) {
        final var content = new byte[size];
        new Random(size).nextBytes(content);
        Arrays.fill(content, size / 2, size, (byte) 'a');
        return content;
    }

    private static byte[] deflate(final byte[] content, final int level) {
        final var bytes = new ByteArrayOutputStream();
        final var buffer = new byte[1 << 16];
        try (var deflater = new Deflater(level, true)) {
            deflater.setInput(content);
            deflater.finish();
            while (!deflater.finished()) {
                bytes.write(buffer, 0, deflater.deflate(buffer));
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] member(final byte[] deflated, final byte[] content) {
        final var checksum = new CRC32();
        checksum.update(content);
        return ByteBuffer.allocate(HEADER.length + deflated.length + 8).put(HEADER).put(deflated)
                .put(trailer(checksum, content.length)).array();
    }

    private static byte[] trailer(final CRC32 checksum, final long length) {
        return ByteBuffer.allocate(8).order(LITTLE_ENDIAN).putInt((int) checksum.getValue()).putInt((int) length)
                .array();
    }

    /**
     * Writes a header and deflate data that unpacks to exactly as many zeros as allowed, without its end, and returns
     * their checksum.
     */
    private static CRC32 writeZeros(final GzipUnpacker unpacker) throws IOException {
        final var zeros = new byte[1 << 16];
        final var piece = Gzips.zeroPiece();
        final var checksum = new CRC32();
        write(unpacker, HEADER);
        for (var left = GzipUnpacker.MAX_BYTES; left > 0; left -= zeros.length) {
            write(unpacker, piece);
            checksum.update(zeros);
        }
        return checksum;
    }

    /** Writes this many bytes of empty blocks, the last one cut off if their length does not divide it. */
    private static void writeEmptyBlocks(final GzipUnpacker unpacker, final long bytes) throws IOException {
        final var chunk = EMPTY_BLOCK.repeat(1 << 13).getBytes(ISO_8859_1);
        for (var left = bytes; left > 0; left -= chunk.length) {
            unpacker.write(chunk, 0, (int) Math.min(left, chunk.length));
        }
    }
}
