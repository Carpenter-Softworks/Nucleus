package de.vptr.nucleus.e2e;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/** The archives of the packages and images that the tests make. */
final class Tar {

    private static final int BLOCK = 512;

    private Tar() {
    }

    /** Returns a tar, in the ustar format, of these files by their paths, in the map's order. */
    static byte[] of(final Map<String, byte[]> files) {
        final var bytes = new ByteArrayOutputStream();
        files.forEach((path, content) -> entry(bytes, path, content));
        // Two empty blocks end the archive.
        bytes.writeBytes(new byte[2 * BLOCK]);
        return bytes.toByteArray();
    }

    static byte[] gzip(final byte[] content) {
        final var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write(content);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    /** A header block, then the content, padded to whole blocks. */
    private static void entry(final ByteArrayOutputStream out, final String path, final byte[] content) {
        final var header = new byte[BLOCK];
        field(header, 0, path);
        field(header, 100, "0000644");
        field(header, 108, "0000000");
        field(header, 116, "0000000");
        field(header, 124, "%011o".formatted(content.length));
        field(header, 136, "%011o".formatted(0));
        // The checksum is made with its own field full of spaces.
        Arrays.fill(header, 148, 156, (byte) ' ');
        field(header, 156, "0");
        field(header, 257, "ustar");
        field(header, 263, "00");
        var sum = 0;
        for (final var one : header) {
            sum += Byte.toUnsignedInt(one);
        }
        field(header, 148, "%06o\0".formatted(sum));
        out.writeBytes(header);
        out.writeBytes(content);
        out.writeBytes(new byte[(BLOCK - content.length % BLOCK) % BLOCK]);
    }

    private static void field(final byte[] header, final int offset, final String value) {
        final var bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, header, offset, bytes.length);
    }
}
