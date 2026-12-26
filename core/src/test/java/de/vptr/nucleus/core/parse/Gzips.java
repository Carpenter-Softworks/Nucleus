package de.vptr.nucleus.core.parse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/** GZIP data for tests. */
public final class Gzips {

    private Gzips() {
    }

    /** The content as one GZIP member. */
    public static byte[] gzip(final byte[] content) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write(content);
        }
        return bytes.toByteArray();
    }

    /**
     * Deflate data that unpacks to 64 KiB of zeros. It can be written again and again, which makes a large input
     * quickly: after a full flush it needs nothing that came before.
     */
    public static byte[] zeroPiece() {
        final var piece = new byte[1 << 10];
        try (var deflater = new Deflater(Deflater.BEST_COMPRESSION, true)) {
            deflater.setInput(new byte[1 << 16]);
            return Arrays.copyOf(piece, deflater.deflate(piece, 0, piece.length, Deflater.FULL_FLUSH));
        }
    }
}
