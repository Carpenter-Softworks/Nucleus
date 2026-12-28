package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import org.tukaani.xz.BasicArrayCache;
import org.tukaani.xz.MemoryLimitException;
import org.tukaani.xz.XZInputStream;

/**
 * Reads an apt {@code Packages} index, which is unpacked or packed with GZIP or XZ, as told by its first bytes. Of each
 * stanza only {@code Filename} and {@code SHA256} are read.
 *
 * <p>
 * A stanza that lacks one of the two, has one of them twice, has one on a line that is too long or continues one on a
 * further line is skipped, since a client could read it another way. A limit that is passed, on the bytes as they come,
 * the unpacked bytes, the stanzas, the file names, the empty GZIP members or the memory for XZ, damage and a cut-off
 * archive end in a {@link RefusedDocumentException}. What the stream throws leaves as it is. A GZIP that is cut off or
 * damaged in the header of a later member is taken to end before it, as the JDK reads it.
 */
public final class PackagesReader {

    /**
     * About three times the unpacked size of the largest index of a distribution. It holds for the packed bytes too,
     * since an index may be plain and much can be packed that unpacks to nothing.
     */
    static final long MAX_BYTES = 1L << 28;
    /** A large index has some 65,000 stanzas. */
    static final int MAX_STANZAS = 250_000;
    /**
     * Of all file names that are given out, each with what the caller puts before it, which a client can choose through
     * the request path: 250,000 names after some 900 characters take about 300 MB of heap. The largest index in use has
     * some 65,000 names of about 80 characters.
     */
    static final int MAX_NAMES = 32 << 20;
    /** The two fields that are read are far shorter. A longer line is cut while it is read, so it is never held. */
    static final int MAX_LINE = 4 * 1024;
    /** Enough for every preset of {@code xz}, the largest of which has a dictionary of 64 MiB. */
    private static final int XZ_MEMORY_KIB = 66 * 1024;
    /**
     * The JDK's GZIP reader calls itself for each member that unpacks to nothing, so some thousands of them overflow
     * the stack. Indexes in use have one such member at most.
     */
    static final int MAX_EMPTY_MEMBERS = 64;

    // Patterns, whose case matching is for ASCII alone, as that of a field name is.
    private static final Pattern FILENAME = Pattern.compile("Filename", Pattern.CASE_INSENSITIVE);
    private static final Pattern SHA256 = Pattern.compile("SHA256", Pattern.CASE_INSENSITIVE);

    private static final byte[] GZIP = { 0x1f, (byte) 0x8b };
    private static final byte[] XZ = { (byte) 0xfd, '7', 'z', 'X', 'Z', 0 };
    private static final byte[] BZIP2 = { 'B', 'Z', 'h' };

    private PackagesReader() {
    }

    /**
     * Whether content that starts with these bytes is something that {@link #read} takes. They are the first 6, or all
     * of the content if it is shorter.
     */
    public static boolean reads(final byte[] start) {
        return start.length == 0 || startsWith(start, GZIP) || startsWith(start, XZ)
                || (isLetter(start[0]) && !startsWith(start, BZIP2));
    }

    /**
     * Gives {@code Filename} and {@code SHA256} of each stanza to the consumer, in the order of the index, and closes
     * the stream. Use nothing of it until this has returned without an exception.
     *
     * @param prefix
     *            how many characters the caller puts before each file name, which count to {@code MAX_NAMES}
     */
    @SuppressWarnings("PMD.PreserveStackTrace") // a library's text is never passed on
    public static void read(final InputStream content, final int prefix, final BiConsumer<String, String> listed)
            throws IOException {
        // The source keeps what the stream throws: both unpackers take an EOFException for their own, and the one for
        // GZIP swallows any IOException while it looks for a further member. So the bound of the packed bytes is
        // beneath it.
        final var source = new SourceStream(new BoundedStream(content, MAX_BYTES, "A package index"));
        try (source; var index = unpacked(new BufferedInputStream(source))) {
            stanzas(new BoundedStream(index, MAX_BYTES, "A package index's unpacked content"),
                    new Stanzas(prefix, listed));
        } catch (final RefusedDocumentException e) {
            source.intact();
            throw e;
        } catch (final MemoryLimitException e) {
            throw new RefusedDocumentException("XZ that needs more than the " + XZ_MEMORY_KIB + " KiB allowed");
        } catch (final IOException e) {
            source.intact();
            throw new RefusedDocumentException("A package index that is damaged or cut off");
        }
        source.intact();
    }

    private static InputStream unpacked(final BufferedInputStream content) throws IOException {
        content.mark(XZ.length);
        final var start = content.readNBytes(XZ.length);
        content.reset();
        if (!reads(start)) {
            throw new RefusedDocumentException("A package index in a form that is not read");
        }
        // Without a cache, each XZ block gets a new dictionary, also one that unpacks to nothing.
        return startsWith(start, GZIP) ? new Members(content)
                : startsWith(start, XZ) ? new XZInputStream(content, XZ_MEMORY_KIB, true, new BasicArrayCache())
                : content;
    }

    private static void stanzas(final InputStream index, final Stanzas stanzas) throws IOException {
        final var chunk = new byte[1 << 16];
        final var line = new byte[MAX_LINE];
        var length = 0;
        var cut = false;
        for (var count = index.read(chunk); count >= 0; count = index.read(chunk)) {
            for (var i = 0; i < count; i++) {
                if (chunk[i] == '\n') {
                    stanzas.line(new String(line, 0, length, UTF_8), cut);
                    length = 0;
                    cut = false;
                } else if (length < MAX_LINE) {
                    line[length++] = chunk[i];
                } else {
                    cut = true;
                }
            }
        }
        // The last line needs no line break, and the end ends a stanza as an empty line does.
        stanzas.line(new String(line, 0, length, UTF_8), cut);
        stanzas.line("", false);
    }

    private static boolean startsWith(final byte[] content, final byte[] start) {
        return content.length >= start.length && Arrays.equals(content, 0, start.length, start, 0, start.length);
    }

    private static boolean isLetter(final byte first) {
        return (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z');
    }

    /** A GZIP of any number of members, of which only so many may in a row unpack to nothing. */
    private static final class Members extends GZIPInputStream {

        /** How deep the reader has called itself. */
        private int depth;

        Members(final InputStream content) throws IOException {
            super(content);
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            if (this.depth > MAX_EMPTY_MEMBERS) {
                throw new RefusedDocumentException(
                        "A GZIP with more than " + MAX_EMPTY_MEMBERS + " empty members in a row");
            }
            this.depth++;
            try {
                return super.read(buffer, offset, length);
            } finally {
                this.depth--;
            }
        }
    }

    /** Puts the lines together to stanzas. */
    private static final class Stanzas {

        private final int prefix;
        private final BiConsumer<String, String> listed;
        private Optional<String> filename = Optional.empty();
        private Optional<String> sha256 = Optional.empty();
        private int count;
        private long names;
        /** Whether the field that was begun last is one of the two that are read. */
        private boolean wanted;
        private boolean open;
        private boolean skipped;

        Stanzas(final int prefix, final BiConsumer<String, String> listed) {
            this.prefix = prefix;
            this.listed = listed;
        }

        /** Takes the next line without its line break; {@code cut} says that its end is missing. */
        void line(final String line, final boolean cut) throws RefusedDocumentException {
            if (line.isEmpty() || "\r".equals(line)) {
                this.end();
                return;
            }
            if (!this.open) {
                if (++this.count > MAX_STANZAS) {
                    throw new RefusedDocumentException(
                            "A package index with more than the " + MAX_STANZAS + " stanzas allowed");
                }
                this.open = true;
            }
            this.field(line, cut);
        }

        private void field(final String line, final boolean cut) {
            // A line that starts with a space or a tab continues the field before it.
            if (line.charAt(0) == ' ' || line.charAt(0) == '\t') {
                this.skipped |= this.wanted;
                return;
            }
            final var colon = line.indexOf(':');
            if (colon < 0) {
                return;
            }
            // Stripped, so that a second field with a space before the colon counts as the same one.
            final var name = line.substring(0, colon).stripTrailing();
            final var value = Optional.of(line.substring(colon + 1).strip());
            final var isFilename = FILENAME.matcher(name).matches();
            final var isSha256 = SHA256.matcher(name).matches();
            this.wanted = isFilename || isSha256;
            if (isFilename) {
                this.skipped |= cut || this.filename.isPresent();
                this.filename = value;
            } else if (isSha256) {
                this.skipped |= cut || this.sha256.isPresent();
                this.sha256 = value;
            }
        }

        private void end() throws RefusedDocumentException {
            if (!this.skipped && this.filename.isPresent() && this.sha256.isPresent()) {
                this.names += this.prefix + this.filename.get().length();
                if (this.names > MAX_NAMES) {
                    throw new RefusedDocumentException("A package index whose file names, with what is put before them,"
                            + " have more than the " + MAX_NAMES + " characters allowed");
                }
                this.listed.accept(this.filename.get(), this.sha256.get());
            }
            this.filename = Optional.empty();
            this.sha256 = Optional.empty();
            this.open = false;
            this.skipped = false;
            this.wanted = false;
        }
    }
}
