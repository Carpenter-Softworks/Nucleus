package de.vptr.nucleus.core.parse;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipInputStream;

/**
 * Reads a ZIP or JAR from an upstream, entry by entry, as a stream. Nothing is written to disk.
 *
 * <p>
 * It refuses more than {@link #MAX_BYTES} bytes, packed or unpacked over all entries together, more than
 * {@link #MAX_ENTRIES} entries, two entries of the same name, an input without an entry and an entry that starts like a
 * ZIP. Entry names come from the upstream and are not safe to use as paths or to log. Each of these refusals is a
 * {@link RefusedDocumentException}. An archive that is damaged in another way fails with an {@link IOException} of the
 * JDK. What the archive's stream throws leaves as it is.
 *
 * <p>
 * Checks run only as far as the caller has read: use nothing from the archive until {@link #next()} has returned empty.
 * After an exception, every further call of it and every read of content fails.
 *
 * <p>
 * Whatever follows an entry and is no entry itself ends the archive. The stream is then read to its end, so that a
 * connection behind it can be kept, and what is read there counts as packed bytes but is not looked at. So an archive
 * that is cut off or damaged there looks complete unless its stream fails, and entries that come later or that only the
 * directory at the end names are not seen.
 */
final class ArchiveReader implements Closeable {

    static final long MAX_BYTES = 128L << 20;
    static final int MAX_ENTRIES = 16;

    /** A local file header, the only start of a nested ZIP that this class could read. */
    private static final byte[] LOCAL_HEADER = { 'P', 'K', 3, 4 };

    private final SourceStream source;
    /** The archive's bytes as they come, up to the limit. */
    private final InputStream packed;
    private final ZipInputStream zip;
    private final InputStream unpacked;
    private final Set<String> names = new HashSet<>();
    private InputStream content = new Content(InputStream.nullInputStream());
    private boolean ended;
    /** Set while anything is read, and left set by a failure. */
    private boolean broken;

    /** Reads the archive from the given stream, which {@link #close()} closes. */
    ArchiveReader(final InputStream content) {
        // Packed input needs a limit of its own: empty deflate blocks unpack to nothing.
        this.source = new SourceStream(content);
        this.packed = new BoundedStream(this.source, MAX_BYTES, "An archive");
        this.zip = new ZipInputStream(this.packed);
        this.unpacked = new BoundedStream(this.zip, MAX_BYTES, "An archive's unpacked content");
    }

    /** Moves to the next entry and returns its name, or empty after the last one. */
    Optional<String> next() throws IOException {
        this.begin();
        final var name = this.nextEntry();
        this.broken = false;
        return name;
    }

    private Optional<String> nextEntry() throws IOException {
        this.content = new Content(InputStream.nullInputStream());
        // getNextEntry() would unpack the rest of the entry itself, past the limit.
        this.unpacked.transferTo(OutputStream.nullOutputStream());
        // Asked again after the end, ZipInputStream would look for entries further on.
        if (this.ended) {
            return Optional.empty();
        }
        final var entry = this.zip.getNextEntry();
        // The JDK takes an EOFException of the stream, at the start of an entry, for the end of the archive.
        this.source.intact();
        if (entry == null) {
            if (this.names.isEmpty()) {
                throw new RefusedDocumentException("Not a ZIP, or no entry in it");
            }
            // The JDK stops at the directory.
            this.packed.transferTo(OutputStream.nullOutputStream());
            this.ended = true;
            return Optional.empty();
        }
        if (this.names.size() == MAX_ENTRIES) {
            throw new RefusedDocumentException("More than " + MAX_ENTRIES + " entries");
        }
        if (!this.names.add(entry.getName())) {
            throw new RefusedDocumentException("Two entries of the same name");
        }
        this.content = this.checked();
        return Optional.of(entry.getName());
    }

    /** The current entry's content, valid until the next call of {@link #next()}. */
    InputStream content() {
        return this.content;
    }

    @Override
    public void close() throws IOException {
        this.zip.close();
    }

    /** Comes before anything is read, and fails if anything has failed before. */
    private void begin() throws IOException {
        if (this.broken) {
            throw new IOException("The archive was refused before");
        }
        this.broken = true;
    }

    private InputStream checked() throws IOException {
        final var entry = new PushbackInputStream(this.unpacked, LOCAL_HEADER.length);
        final var start = entry.readNBytes(LOCAL_HEADER.length);
        if (Arrays.equals(start, LOCAL_HEADER)) {
            throw new RefusedDocumentException("An archive inside the archive");
        }
        entry.unread(start);
        return new Content(entry);
    }

    /**
     * What a caller reads of an entry. Closing it does nothing: a parser may close what it reads, and the archive has
     * to stay open.
     */
    private final class Content extends InputStream {

        private final InputStream entry;

        Content(final InputStream entry) {
            this.entry = entry;
        }

        @Override
        public int read() throws IOException {
            final var one = this.readNBytes(1);
            return one.length == 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            if (!this.equals(ArchiveReader.this.content)) {
                throw new IOException("Not the current entry");
            }
            ArchiveReader.this.begin();
            final var read = this.entry.read(buffer, offset, length);
            ArchiveReader.this.broken = false;
            return read;
        }
    }
}
