package de.vptr.nucleus.core.parse;

import static java.nio.ByteOrder.LITTLE_ENDIAN;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipException;

/**
 * Unpacks a GZIP from an upstream that is given to it piece by piece. It is handed its bytes instead of reading a
 * stream, because the caller stores the packed bytes as they pass.
 *
 * <p>
 * It takes one member without optional header fields and with nothing after it. It refuses more than {@link #MAX_BYTES}
 * bytes of packed input, more than {@link #MAX_BYTES} unpacked bytes and a header with a flag set, which it does not
 * read, with a {@link RefusedDocumentException}. Damage ends in a {@link ZipException}, which the log does not mark as
 * a security event: that is left to the caller.
 *
 * <p>
 * The checksum and the length are at the end: use nothing of the unpacked bytes until {@link #finish()} has returned
 * without an exception. After an exception, and after {@link #close()}, every further call of {@link #write} and
 * {@link #finish()} fails.
 */
public final class GzipUnpacker implements Closeable {

    static final long MAX_BYTES = 1L << 31;

    /** The magic number and the method, deflate, which the flag byte follows. */
    private static final byte[] START = { 0x1f, (byte) 0x8b, 8 };
    private static final int HEADER_LENGTH = 10;
    /** The CRC-32 and the length modulo 2^32 of the unpacked bytes. */
    private static final int TRAILER_LENGTH = 8;

    private final Sink unpacked;
    private final Inflater inflater = new Inflater(true);
    private final CRC32 checksum = new CRC32();
    private final byte[] output = new byte[1 << 16];
    private final byte[] trailer = new byte[TRAILER_LENGTH];
    private long packedCount;
    private long unpackedCount;
    private int headerRead;
    private int trailerRead;
    /** Set while anything is read, and left set by a failure and by closing. */
    private boolean broken;

    /** Gives the unpacked bytes to the sink. */
    public GzipUnpacker(final Sink unpacked) {
        this.unpacked = unpacked;
    }

    /** Takes the next packed bytes, and gives the sink what they unpack to. */
    public void write(final byte[] packed, final int offset, final int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, packed.length);
        this.begin();
        this.packedCount += length;
        checkSize(this.packedCount);
        final var end = offset + length;
        var at = offset;
        while (at < end && this.headerRead < HEADER_LENGTH) {
            this.header(packed[at++]);
        }
        if (at < end && !this.inflater.finished()) {
            at = end - this.inflate(packed, at, end - at);
        }
        while (at < end) {
            this.trailer(packed[at++]);
        }
        this.broken = false;
    }

    /** Says that no more bytes follow, and fails if the GZIP is not complete. */
    public void finish() throws IOException {
        this.begin();
        if (this.trailerRead < TRAILER_LENGTH) {
            throw new ZipException("A GZIP that is cut off");
        }
        this.broken = false;
    }

    @Override
    public void close() {
        this.broken = true;
        this.inflater.end();
    }

    /** Comes before anything is read, and fails if anything has failed before. */
    private void begin() throws IOException {
        if (this.broken) {
            throw new IOException("The input was refused or the reader closed");
        }
        this.broken = true;
    }

    private void header(final byte next) throws IOException {
        if (this.headerRead < START.length && next != START[this.headerRead]) {
            throw new ZipException("Not a GZIP of deflate data");
        }
        if (this.headerRead == START.length && next != 0) {
            throw new RefusedDocumentException("A GZIP header with optional fields, which are not read");
        }
        this.headerRead++;
    }

    /** Returns how many of the bytes are left over after the end of the deflate data. */
    @SuppressWarnings("PMD.PreserveStackTrace") // a parser's text is never passed on
    private int inflate(final byte[] packed, final int offset, final int length) throws IOException {
        this.inflater.setInput(packed, offset, length);
        try {
            // Output can be left when all input is taken, so ask until nothing more comes.
            for (var count = this.inflater.inflate(this.output); count > 0;
                    count = this.inflater.inflate(this.output)) {
                this.unpackedCount += count;
                checkSize(this.unpackedCount);
                this.checksum.update(this.output, 0, count);
                this.unpacked.take(this.output, 0, count);
            }
        } catch (final DataFormatException e) {
            throw new ZipException("Damaged deflate data in a GZIP");
        }
        return this.inflater.getRemaining();
    }

    private void trailer(final byte next) throws ZipException {
        if (this.trailerRead == TRAILER_LENGTH) {
            throw new ZipException("Data after the end of a GZIP");
        }
        this.trailer[this.trailerRead++] = next;
        if (this.trailerRead == TRAILER_LENGTH) {
            final var expected = ByteBuffer.wrap(this.trailer).order(LITTLE_ENDIAN);
            if (expected.getInt() != (int) this.checksum.getValue()) {
                throw new ZipException("A GZIP that does not fit its checksum");
            }
            if (expected.getInt() != (int) this.unpackedCount) {
                throw new ZipException("A GZIP that does not fit its length");
            }
        }
    }

    private static void checkSize(final long count) throws RefusedDocumentException {
        if (count > MAX_BYTES) {
            throw new RefusedDocumentException("Larger than the " + MAX_BYTES + " bytes allowed");
        }
    }

    /** Takes the unpacked bytes. The buffer is used again, so it must not be kept. */
    @FunctionalInterface
    public interface Sink {
        /** Takes the bytes of the buffer from the offset on. */
        // Not named write: SpotBugs (EI_EXPOSE_REP2) takes a type with a method of that name for mutable state,
        // and then refuses to have it kept in a field.
        void take(byte[] buffer, int offset, int length);
    }
}
