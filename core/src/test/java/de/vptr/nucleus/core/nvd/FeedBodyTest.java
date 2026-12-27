package de.vptr.nucleus.core.nvd;

import static de.vptr.nucleus.core.parse.Gzips.gzip;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Arrays;
import java.util.zip.ZipException;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.parse.Gzips;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

class FeedBodyTest {

    private static final String HOST = "nvd.example.org";
    private static final byte[] JSON = "{\"vulnerabilities\":[]}".repeat(100).getBytes(UTF_8);

    @Test
    void passesOnFeedThatFitsItsMeta() throws IOException {
        final var packed = gzip(JSON);
        try (var body = body(packed, meta(packed.length, JSON))) {
            assertArrayEquals(packed, body.readAllBytes());
            assertEquals(-1, body.read());
            assertEquals(-1, body.read(new byte[8]));
        }
    }

    @Test
    void passesOnFeedReadByteByByte() throws IOException {
        final var packed = gzip(JSON);
        final var bytes = new ByteArrayOutputStream();
        try (var body = body(packed, meta(packed.length, JSON))) {
            for (var next = body.read(); next >= 0; next = body.read()) {
                bytes.write(next);
            }
            assertEquals(-1, body.read());
        }
        assertArrayEquals(packed, bytes.toByteArray());
    }

    @Test
    void refusesAnotherHash() throws IOException {
        final var packed = gzip(JSON);
        final var refusal = assertRefused(packed, meta(packed.length, new byte[0]));
        assertInstanceOf(UntrustedContentException.class, refusal);
        assertEquals(HOST + ": The content has [" + Digest.sha256Of(JSON) + "], but expected one of ["
                + Digest.sha256Of(new byte[0]) + "]", refusal.getMessage());
        assertNull(refusal.getCause());
    }

    @Test
    void refusesDamagedGzip() throws IOException {
        final var packed = gzip(JSON);
        // The checksum in the trailer.
        packed[packed.length - 8]++;
        assertDamaged(packed);
    }

    @Test
    void refusesCutOffGzip() throws IOException {
        final var packed = gzip(JSON);
        assertDamaged(Arrays.copyOf(packed, packed.length - 1));
    }

    @Test
    void refusesAnotherLength() throws IOException {
        final var packed = gzip(JSON);
        final var refusal = assertRefused(packed, meta(packed.length + 1, JSON));
        assertEquals(IOException.class, refusal.getClass());
        assertEquals(HOST + ": a feed of another length than its .meta names", refusal.getMessage());
    }

    @Test
    void refusesLongerBodyAtTheReadThatExceedsTheLength() throws IOException {
        final var packed = gzip(JSON);
        // The unpacker would refuse this flag, which comes with the bytes that are too many.
        packed[3] = 8;
        final var twoReads = new FilterInputStream(new ByteArrayInputStream(packed)) {
            private int reads;

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                assertTrue(++this.reads <= 2, "read past the refusal");
                return super.read(buffer, offset, 2);
            }
        };
        try (var body = new FeedBody(twoReads, meta(2, JSON), HOST)) {
            final var buffer = new byte[8];
            assertEquals(2, body.read(buffer));
            final var refusal = assertThrows(IOException.class, () -> body.read(buffer));
            assertEquals(IOException.class, refusal.getClass());
            assertEquals(HOST + ": a feed of another length than its .meta names", refusal.getMessage());
            assertSame(refusal, assertThrows(IOException.class, () -> body.read(buffer)));
        }
    }

    @Test
    void refusesFeedThatUnpacksToMoreThanAllowed() throws IOException {
        final var bytes = new ByteArrayOutputStream();
        // The header, and one piece of 64 KiB more than the 2 GiB allowed.
        bytes.write(gzip(new byte[0]), 0, 10);
        final var piece = Gzips.zeroPiece();
        for (var i = 0; i <= 1 << 15; i++) {
            bytes.write(piece);
        }
        final var packed = bytes.toByteArray();
        assertRefusedGzip("Larger than the 2147483648 bytes allowed", packed);
    }

    @Test
    void refusesHeaderWithFlag() throws IOException {
        final var packed = gzip(JSON);
        packed[3] = 8;
        assertRefusedGzip("A GZIP header with optional fields, which are not read", packed);
    }

    @Test
    void passesOnFailureOfTheUpstream() throws IOException {
        final var failure = new IOException("connection lost");
        try (var body = new FeedBody(new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw failure;
            }
        }, meta(1, JSON), HOST)) {
            assertSame(failure, assertThrows(IOException.class, body::read));
        }
    }

    @Test
    void closesUnreadBodyWithoutReadingIt() throws IOException {
        final var packed = new Unread();
        final var body = new FeedBody(packed, meta(1, JSON), HOST);
        body.close();
        body.close();
        assertEquals(2, packed.closed);
    }

    /** Fails on every read. */
    private static final class Unread extends InputStream {
        private int closed;

        @Override
        public int read() {
            throw new AssertionError("read");
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) {
            throw new AssertionError("read");
        }

        @Override
        public void close() {
            this.closed++;
        }
    }

    private static void assertDamaged(final byte[] packed) throws IOException {
        final var refusal = assertRefused(packed, meta(packed.length, JSON));
        assertInstanceOf(UntrustedContentException.class, refusal);
        assertEquals(HOST + ": a damaged GZIP", refusal.getMessage());
        assertInstanceOf(ZipException.class, refusal.getCause());
    }

    /** Reads the whole feed, and checks that a later read throws the same. */
    private static IOException assertRefused(final byte[] packed, final FeedMeta meta) throws IOException {
        try (var body = body(packed, meta)) {
            final var refusal = assertThrows(IOException.class, body::readAllBytes);
            assertSame(refusal, assertThrows(IOException.class, body::read));
            return refusal;
        }
    }

    /** The unpacker's refusal is the cause: the log goes by its type and prints its text. */
    private static void assertRefusedGzip(final String reason, final byte[] packed) throws IOException {
        final var refusal = assertRefused(packed, meta(packed.length, JSON));
        assertEquals(HOST + ": a GZIP that was refused", refusal.getMessage());
        assertEquals(reason, assertInstanceOf(RefusedDocumentException.class, refusal.getCause()).getMessage());
    }

    private static FeedBody body(final byte[] packed, final FeedMeta meta) {
        return new FeedBody(new ByteArrayInputStream(packed), meta, HOST);
    }

    private static FeedMeta meta(final long gzSize, final byte[] unpacked) {
        return new FeedMeta(Instant.EPOCH, gzSize, Digest.sha256Of(unpacked));
    }
}
