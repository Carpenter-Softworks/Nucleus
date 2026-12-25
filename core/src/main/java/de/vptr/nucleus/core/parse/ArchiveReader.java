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
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * Reads a ZIP or JAR from an upstream, entry by entry, as a stream. Nothing is written to disk.
 *
 * <p>
 * It refuses more than 128 MiB unpacked over all entries together, more than 16 entries, two entries of the same name,
 * an input without an entry and an entry that is itself a ZIP. Entry names come from the upstream and are not safe to
 * use as paths.
 *
 * <p>
 * The directory at the end of a ZIP is not compared with the entries read, so an archive cut off between two entries
 * looks complete. After an exception, nothing more may be taken from the archive.
 */
public final class ArchiveReader implements Closeable {

    static final long MAX_BYTES = 128L << 20;
    static final int MAX_ENTRIES = 16;

    /** A local file header, the only start of a nested ZIP that this class could read. */
    private static final byte[] LOCAL_HEADER = { 'P', 'K', 3, 4 };

    private final ZipInputStream zip;
    private final InputStream unpacked;
    private final Set<String> names = new HashSet<>();
    private InputStream content = InputStream.nullInputStream();
    private boolean ended;

    public ArchiveReader(final InputStream content) {
        this.zip = new ZipInputStream(content);
        this.unpacked = new BoundedStream(this.zip, MAX_BYTES);
    }

    /** Moves to the next entry and returns its name, or empty after the last one. */
    public Optional<String> next() throws IOException {
        this.content = InputStream.nullInputStream();
        // getNextEntry() would unpack the rest of the entry itself, past the limit.
        this.unpacked.transferTo(OutputStream.nullOutputStream());
        // Asked again after the end, ZipInputStream would look for entries further on.
        if (this.ended) {
            return Optional.empty();
        }
        final var entry = this.zip.getNextEntry();
        if (entry == null) {
            if (this.names.isEmpty()) {
                throw new ZipException("Not a ZIP, or no entry in it");
            }
            this.ended = true;
            return Optional.empty();
        }
        if (this.names.size() == MAX_ENTRIES) {
            throw new ZipException("More than " + MAX_ENTRIES + " entries");
        }
        if (!this.names.add(entry.getName())) {
            throw new ZipException("Two entries of the same name");
        }
        this.content = this.checked();
        return Optional.of(entry.getName());
    }

    /** The current entry's content, valid until the next call of {@link #next()}. */
    public InputStream content() {
        return this.content;
    }

    @Override
    public void close() throws IOException {
        this.zip.close();
    }

    private InputStream checked() throws IOException {
        final var entry = new PushbackInputStream(this.unpacked, LOCAL_HEADER.length) {
            @Override
            public void close() {
                // a parser may close what it reads, and the archive has to stay open
            }
        };
        final var start = entry.readNBytes(LOCAL_HEADER.length);
        if (Arrays.equals(start, LOCAL_HEADER)) {
            throw new ZipException("An archive inside the archive");
        }
        entry.unread(start);
        return entry;
    }
}
