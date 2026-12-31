package de.vptr.nucleus.core.parse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import de.vptr.nucleus.core.digest.RefusedContentException;

/**
 * An archive with this one entry. Equal content gives equal bytes.
 *
 * <p>
 * The archive is a ZIP, which is packed while it is read: the content is read only as far as this stream is read, and
 * not held. The bytes are equal as long as the JDK and its compression library are the same.
 *
 * <p>
 * The archive is complete only at the end of this stream. No byte beyond the given limit leaves it, which fails
 * instead. That is a {@link RefusedContentException}, since what the upstream sent is then not served. What the
 * content's stream throws leaves as it is. After an exception, every further read fails.
 */
public final class PackedEntry extends SteppedStream {

    /**
     * The entry's time, as the archive holds it, without a time zone. It is fixed, or every refresh would give the same
     * content other bytes and another {@code ETag}.
     */
    private static final LocalDateTime TIME = LocalDateTime.of(2000, 1, 1, 0, 0);
    private static final int BLOCK_BYTES = 8192;

    private final String name;
    private final InputStream content;
    private final long maxBytes;
    private final ByteArrayOutputStream packed = new ByteArrayOutputStream();
    private final ZipOutputStream zip = new ZipOutputStream(this.packed);
    private final byte[] block = new byte[BLOCK_BYTES];
    /** How much was packed so far. */
    private long size;
    private boolean started;
    private boolean ended;

    /** Packs the content as the entry of that name. {@link #close()} closes the content's stream. */
    public PackedEntry(final String name, final InputStream content, final long maxBytes) {
        this.name = name;
        this.content = content;
        this.maxBytes = maxBytes;
    }

    @Override
    Optional<InputStream> step() throws IOException {
        if (this.ended) {
            return Optional.empty();
        }
        this.pack();
        // The deflater holds its input back, so most blocks add nothing here.
        this.size += this.packed.size();
        if (this.size > this.maxBytes) {
            throw new RefusedContentException("The packed archive is larger than allowed");
        }
        return taken(this.packed);
    }

    /** Closes the content's stream too, without reading the rest. */
    @Override
    public void close() throws IOException {
        super.close();
        // Closing the ZIP stream frees the deflater. What it writes then stays in memory.
        try (this.content) {
            this.zip.close();
        }
    }

    /** Packs the next block of the content, and after the last one the archive's directory. */
    private void pack() throws IOException {
        if (!this.started) {
            final var entry = new ZipEntry(this.name);
            // setTime would go through the default time zone.
            entry.setTimeLocal(TIME);
            this.zip.putNextEntry(entry);
            this.started = true;
        }
        // Full blocks, so that the deflater sees the same input however the content's stream splits it.
        final var count = this.content.readNBytes(this.block, 0, this.block.length);
        this.zip.write(this.block, 0, count);
        if (count < this.block.length) {
            this.zip.finish();
            this.ended = true;
        }
    }
}
