package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Gzips.gzip;
import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

import com.sun.management.ThreadMXBean;

@SuppressWarnings("PMD.TooManyMethods") // one test for each limit and each refusal, and their helpers
class PackagesReaderTest {

    private static final String TWO = """
            Package: a
            Filename: pool/a.deb
            SHA256: aa

            Package: b
            Filename: pool/b.deb
            SHA256: bb
            """;
    private static final List<String> BOTH = List.of("pool/a.deb aa", "pool/b.deb bb");

    @Test
    void readsPlainGzipAndXz() throws IOException {
        final var plain = TWO.getBytes(UTF_8);

        assertEquals(BOTH, listed(plain));
        assertEquals(BOTH, listed(gzip(plain)));
        assertEquals(BOTH, listed(xz(plain)));
        assertEquals(List.of(), listed(new byte[0]));
    }

    @Test
    void readsFieldsInAnyCaseAndSkipsContinuedLines() throws IOException {
        final var index = "filename:  pool/a.deb \r\nDescription: x\n Filename: no\n\tSHA256: no\n"
                + "no colon\nsha256\t: aa\r\n\r\n\n\nFilename: pool/b.deb\nSHA256: bb";

        assertEquals(BOTH, listed(index.getBytes(UTF_8)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "Filename: a\n b\nSHA256: aa", "Filename: a\n\tb\nSHA256: aa",
            "Filename: a\nSHA256: aa\n b", "SHA256: aa\nFilename: a\n\tb", "SHA256: aa\n\tb\nFilename: a",
            "Filename: a\nSHA256: aa\nno colon\n b" })
    void skipsStanzaThatContinuesReadField(final String stanza) throws IOException {
        assertEquals(BOTH, listed((stanza + "\n\n" + TWO).getBytes(UTF_8)));
    }

    @Test
    void readsStanzaThatContinuesAnotherField() throws IOException {
        final var index = """
                Filename: pool/a.deb
                Description: x
                 more
                \tmore
                SHA256: aa
                Package: a
                 a

                Description: y
                 more
                Filename: pool/b.deb
                SHA256: bb
                """;

        assertEquals(BOTH, listed(index.getBytes(UTF_8)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "Filename: a", "SHA256: aa", "Filename: a\nSHA256: aa\nFilename: a",
            "Filename: a\nSHA256: aa\nsha256 : aa", "Package: a" })
    void skipsStanzaWithMissingOrRepeatedField(final String stanza) throws IOException {
        assertEquals(BOTH, listed((stanza + "\n\n" + TWO).getBytes(UTF_8)));
    }

    @Test
    void cutsLongLinesAndSkipsTheirStanza() throws IOException {
        final var longest = "a".repeat(PackagesReader.MAX_LINE - "Filename: ".length());
        final var index = "Depends: " + "x".repeat(100_000) + "\nFilename: " + longest + "\nSHA256: aa\n\n"
                + "Filename: " + longest + "a\nSHA256: aa\n\nFilename: a\nSHA256: "
                + "a".repeat(PackagesReader.MAX_LINE) + "\n\nFilename: b\nSHA256: bb\nFilename: " + longest + "a";

        assertEquals(List.of(longest + " aa"), listed(index.getBytes(UTF_8)));
    }

    @Test
    void readsGzipWithName() throws IOException {
        final var packed = gzip(TWO.getBytes(UTF_8));
        final var named = new ByteArrayOutputStream();
        named.write(packed, 0, 10);
        named.write("Packages\0".getBytes(UTF_8));
        named.write(packed, 10, packed.length - 10);
        final var bytes = named.toByteArray();
        // FNAME
        bytes[3] = 8;

        assertEquals(BOTH, listed(bytes));
    }

    /** The JDK must not take what is available for what is there. */
    @Test
    void readsEveryMemberOfGzipFromStreamThatSaysNothingIsAvailable() throws IOException {
        final var empty = gzip(new byte[0]);
        final var first = gzip("Filename: pool/a.deb\nSHA256: aa\n\n".getBytes(UTF_8));
        final var second = gzip("Filename: pool/b.deb\nSHA256: bb\n".getBytes(UTF_8));

        assertEquals(BOTH, listed(unavailable(join(gzip(TWO.getBytes(UTF_8)), empty))));
        assertEquals(BOTH, listed(unavailable(join(first, empty, second))));
    }

    @Test
    void refusesMoreEmptyMembersInSequenceThanAllowed() throws IOException {
        final var empty = gzip(new byte[0]);
        final var members = new ByteArrayOutputStream();
        members.write(gzip(TWO.getBytes(UTF_8)));
        for (var i = 0; i < PackagesReader.MAX_EMPTY_MEMBERS; i++) {
            members.write(empty);
        }

        assertEquals(BOTH, listed(members.toByteArray()));

        for (var i = 0; i < 100_000; i++) {
            members.write(empty);
        }
        assertEquals("A GZIP with more than 64 empty members in a row", refusal(members.toByteArray()));
    }

    @Test
    void readsXzOfSeveralBlocksAndStreams() throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var xz = new XZOutputStream(bytes, new LZMA2Options())) {
            for (final var at : TWO.getBytes(UTF_8)) {
                xz.write(at);
                if (at == '\n') {
                    xz.endBlock();
                }
            }
        }

        assertEquals(BOTH, listed(bytes.toByteArray()));
        assertEquals(BOTH, listed(join(xz("Filename: pool/a.deb\nSHA256: aa\n\n".getBytes(UTF_8)),
                xz("Filename: pool/b.deb\nSHA256: bb\n".getBytes(UTF_8)))));
    }

    @Test
    void refusesXzThatNeedsMoreMemoryThanAllowed() throws IOException {
        final var packed = xz(TWO.getBytes(UTF_8));
        // The block header follows the 12 bytes of the stream header: size, flags, filter, length, dictionary, padding
        // and CRC-32. 28 stands for 64 MiB, 30 for 128 MiB.
        packed[16] = 28;
        fixHeader(packed);
        assertEquals(BOTH, listed(packed));

        packed[16] = 30;
        fixHeader(packed);
        assertEquals("XZ that needs more than the 67584 KiB allowed", refusal(packed));
    }

    @Test
    void takesExactlyTheUnpackedBytesAllowed() throws IOException {
        assertEquals(List.of(), listed(xs(PackagesReader.MAX_BYTES)));

        final var content = xs(PackagesReader.MAX_BYTES + 1);
        assertEquals("A package index larger than the 268435456 bytes allowed",
                assertThrows(RefusedDocumentException.class, () -> PackagesReader.read(content, 0, (name, sha256) -> {
                })).getMessage());
    }

    /** Plain text alone cannot show which bytes are counted. */
    @Test
    void countsUnpackedBytesOfPackedIndex() throws IOException {
        // Members and streams one after the other, so that only a little has to be packed.
        final var piece = new byte[1 << 20];
        Arrays.fill(piece, (byte) 'x');
        final var pieces = (int) (PackagesReader.MAX_BYTES / piece.length);

        for (final var content : List.of(repeated(gzip(piece), pieces, gzip(new byte[] { 'x' })),
                repeated(xz(piece), pieces, xz(new byte[] { 'x' })))) {
            assertEquals("A package index's unpacked content larger than the 268435456 bytes allowed",
                    refusal(content));
        }
    }

    @Test
    void takesExactlyThePackedBytesAllowed() throws IOException {
        assertEquals(List.of(), listed(emptyGzip(PackagesReader.MAX_BYTES)));

        final var tooLarge = "A package index larger than the 268435456 bytes allowed";
        final var longer = emptyGzip(PackagesReader.MAX_BYTES + 1);
        assertEquals(tooLarge, assertThrows(RefusedDocumentException.class, () -> listed(longer)).getMessage());
        // Behind the end of a member, where the JDK swallows what is thrown.
        final var followed =
                new SequenceInputStream(emptyGzip(PackagesReader.MAX_BYTES), new ByteArrayInputStream(new byte[1]));
        assertEquals(tooLarge, assertThrows(RefusedDocumentException.class, () -> listed(followed)).getMessage());
    }

    /**
     * Counts what is allocated, which does not depend on the machine's speed: a dictionary for each block would come to
     * 6 GiB.
     */
    @Test
    void usesOneDictionaryForAllBlocksOfXz() throws IOException {
        final var content = emptyXzBlocks(100);
        final var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        final var before = threads.getCurrentThreadAllocatedBytes();

        assertEquals(List.of(), listed(content));

        assertTrue(threads.getCurrentThreadAllocatedBytes() - before < 256L << 20);
    }

    @Test
    void takesExactlyTheCharactersOfNamesAllowed() throws IOException {
        // Each of the two names has 10 characters. The stanza without a SHA-256 is not given out, so does not count.
        final var prefix = PackagesReader.MAX_NAMES / 2 - 10;
        final var index = ("Filename: skipped\n\n" + TWO).getBytes(UTF_8);
        final var names = new ArrayList<String>();

        PackagesReader.read(new ByteArrayInputStream(index), prefix, (name, sha256) -> names.add(name));
        assertEquals(List.of("pool/a.deb", "pool/b.deb"), names);

        final var longer = new ByteArrayInputStream(TWO.replace("b.deb", "bb.deb").getBytes(UTF_8));
        final var failure = assertThrows(RefusedDocumentException.class,
                () -> PackagesReader.read(longer, prefix, (name, sha256) -> {
                }));
        assertEquals("A package index whose file names, with what is put before them, have more than the 33554432 "
                + "characters allowed", failure.getMessage());
    }

    @Test
    void takesExactlyTheStanzasAllowed() throws IOException {
        final var allowed = "a\n\n".repeat(PackagesReader.MAX_STANZAS);

        assertEquals(List.of(), listed(allowed.getBytes(UTF_8)));
        assertEquals("A package index with more than the 250000 stanzas allowed",
                refusal((allowed + "a").getBytes(UTF_8)));
    }

    static Stream<byte[]> cutOff() throws IOException {
        final var gzip = gzip(TWO.getBytes(UTF_8));
        final var xz = xz(TWO.getBytes(UTF_8));
        return Stream.of(Arrays.copyOf(gzip, 5), Arrays.copyOf(gzip, 20), Arrays.copyOf(gzip, gzip.length - 1),
                Arrays.copyOf(xz, 8), Arrays.copyOf(xz, 40), Arrays.copyOf(xz, xz.length - 1));
    }

    @ParameterizedTest
    @MethodSource("cutOff")
    void refusesCutOffArchiveWithoutCause(final byte[] content) {
        final var failure = assertThrows(RefusedDocumentException.class, () -> listed(content));

        assertEquals("A package index that is damaged or cut off", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void refusesDamagedArchives() throws IOException {
        final var gzip = gzip(TWO.getBytes(UTF_8));
        gzip[gzip.length - 1]++;
        final var xz = xz(TWO.getBytes(UTF_8));
        xz[30]++;

        assertEquals("A package index that is damaged or cut off", refusal(gzip));
        assertEquals("A package index that is damaged or cut off", refusal(xz));
    }

    static Stream<byte[]> kinds() throws IOException {
        final var plain = TWO.getBytes(UTF_8);
        final var gzip = gzip(plain);
        return Stream.of(plain, gzip, join(gzip, gzip), xz(plain));
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void passesOnWhatTheStreamThrowsWherever(final byte[] content) {
        for (final var thrown : List.of(new EOFException("cut"), new IOException("stalled"))) {
            // At the start, within the first bytes, in the middle and at the end.
            for (final var length : new int[] { 0, 3, content.length / 2, content.length }) {
                final var stream =
                        new SequenceInputStream(new ByteArrayInputStream(content, 0, length), failing(thrown));

                assertSame(thrown, assertThrows(IOException.class, () -> PackagesReader.read(stream, 0, (a, b) -> {
                })));
            }
        }
    }

    /** The JDK takes a failure between two members for the end. */
    @Test
    void passesOnWhatTheStreamThrowsBetweenMembers() throws IOException {
        final var thrown = new IOException("stalled");
        final var packed = gzip(TWO.getBytes(UTF_8));
        final var stream = new SequenceInputStream(new ByteArrayInputStream(packed), failing(thrown));

        assertSame(thrown, assertThrows(IOException.class, () -> PackagesReader.read(stream, 0, (a, b) -> {
        })));
    }

    @Test
    void passesOnWhatTheStreamThrowsBehindRefusal() throws IOException {
        final var thrown = new IOException("stalled");
        final var stream = new SequenceInputStream(new ByteArrayInputStream("BZh9".getBytes(UTF_8)), failing(thrown));

        assertSame(thrown, assertThrows(IOException.class, () -> PackagesReader.read(stream, 0, (a, b) -> {
        })));
    }

    @Test
    void passesOnWhatTheConsumerThrowsAndClosesTheStream() throws IOException {
        final var thrown = new IllegalStateException("full");
        for (final var content : kinds().toList()) {
            final var stream = new CloseRecorder(content);

            assertSame(thrown,
                    assertThrows(IllegalStateException.class, () -> PackagesReader.read(stream, 0, (name, sha256) -> {
                        throw thrown;
                    })));
            assertTrue(stream.closed > 0);
        }
    }

    @Test
    void readsOnlyWhatItCanTake() throws IOException {
        for (final var start : List.of("", "Packag", "p", "BZ", "Bzh9")) {
            assertTrue(PackagesReader.reads(start.getBytes(UTF_8)), start);
        }
        assertTrue(PackagesReader.reads(Arrays.copyOf(gzip(new byte[0]), 2)));
        assertTrue(PackagesReader.reads(Arrays.copyOf(xz(new byte[0]), 6)));
        for (final var start : List.of("BZh9", "BZh", "\n", " a", "1", "[", "`", "{", "@")) {
            assertFalse(PackagesReader.reads(start.getBytes(UTF_8)), start);
        }
        assertFalse(PackagesReader.reads(new byte[] { 0x1f }));
        assertFalse(PackagesReader.reads(Arrays.copyOf(xz(new byte[0]), 5)));
        // zstd
        assertFalse(PackagesReader.reads(new byte[] { 0x28, (byte) 0xb5, 0x2f, (byte) 0xfd }));
        assertEquals("A package index in a form that is not read", refusal("BZh91AY".getBytes(UTF_8)));
    }

    private static List<String> listed(final byte[] content) throws IOException {
        return listed(new ByteArrayInputStream(content));
    }

    private static List<String> listed(final InputStream content) throws IOException {
        final var listed = new ArrayList<String>();
        PackagesReader.read(content, 0, (filename, sha256) -> listed.add(filename + " " + sha256));
        return listed;
    }

    private static String refusal(final byte[] content) {
        return String.valueOf(assertThrows(RefusedDocumentException.class, () -> listed(content)).getMessage());
    }

    private static InputStream unavailable(final byte[] content) {
        return new FilterInputStream(new ByteArrayInputStream(content)) {
            @Override
            public int available() {
                return 0;
            }

            // A byte at a time, so that the reader has nothing left over where a member ends.
            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                return super.read(buffer, offset, Math.min(length, 1));
            }
        };
    }

    private static InputStream failing(final IOException thrown) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                throw thrown;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw thrown;
            }
        };
    }

    /** So many bytes of one endless line. */
    private static InputStream xs(final long length) throws IOException {
        return cycled(new byte[] { 'x' }, length);
    }

    /** The pattern again and again, up to so many bytes, none of which are held. */
    private static InputStream cycled(final byte[] pattern, final long length) throws IOException {
        final var block = repeated(pattern, (1 << 16) / pattern.length, new byte[0]);
        return new InputStream() {
            private long at;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int wanted) {
                if (this.at == length) {
                    return -1;
                }
                final var from = (int) (this.at % block.length);
                final var count = (int) Math.min(Math.min(wanted, block.length - from), length - this.at);
                System.arraycopy(block, from, buffer, offset, count);
                this.at += count;
                return count;
            }
        };
    }

    /** A GZIP of so many bytes that unpacks to nothing: empty stored blocks, and a name to make up the length. */
    private static InputStream emptyGzip(final long length) throws IOException {
        final var block = new byte[] { 0, 0, 0, (byte) 0xff, (byte) 0xff };
        // Around the blocks are 10 bytes of header, the name's end, the last block of 2 and 8 of trailer.
        final var rest = length - 21;
        final var name = "n".repeat((int) (rest % block.length));
        // The third byte is the method and the fourth the flag for a name.
        final var header =
                join(new byte[] { 0x1f, (byte) 0x8b, 8, 8, 0, 0, 0, 0, 0, 0 }, name.getBytes(UTF_8), new byte[1]);
        final var end = new byte[] { 3, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
        return new SequenceInputStream(Collections.enumeration(List.of(new ByteArrayInputStream(header),
                cycled(block, rest - name.length()), new ByteArrayInputStream(end))));
    }

    private static byte[] repeated(final byte[] part, final int times, final byte[] last) throws IOException {
        final var joined = new ByteArrayOutputStream();
        for (var i = 0; i < times; i++) {
            joined.write(part);
        }
        joined.write(last);
        return joined.toByteArray();
    }

    /** An XZ stream of so many blocks without content, each of which asks for a dictionary of 64 MiB. */
    private static byte[] emptyXzBlocks(final int count) throws IOException {
        final var flags = new byte[2];
        final var start = join(new byte[] { (byte) 0xfd, '7', 'z', 'X', 'Z', 0 }, flags, crc32(flags));
        // Of 12 bytes: one filter, LZMA2, whose one property 28 stands for 64 MiB.
        final var header = new byte[] { 2, 0, 0x21, 1, 28, 0, 0, 0 };
        // The end of the LZMA2 data and three bytes of padding.
        final var block = join(header, crc32(header), new byte[4]);
        // Its indicator, then the number of records and each block's unpadded and unpacked length, as varints.
        final var index = new ByteArrayOutputStream();
        index.write(0);
        for (var left = count; left > 0; left >>>= 7) {
            index.write(left > 0x7f ? (left & 0x7f) | 0x80 : left);
        }
        for (var i = 0; i < count; i++) {
            index.write(13);
            index.write(0);
        }
        while (index.size() % 4 != 0) {
            index.write(0);
        }
        final var records = index.toByteArray();
        // The footer names the index's length, its CRC-32 included, in units of 4 bytes less one.
        final var back = join(int32(records.length / 4), flags);
        return join(start, repeated(block, count, records), crc32(records), crc32(back), back, new byte[] { 'Y', 'Z' });
    }

    private static byte[] crc32(final byte[] content) {
        final var crc = new CRC32();
        crc.update(content);
        return int32((int) crc.getValue());
    }

    private static byte[] int32(final int value) {
        return ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(value).array();
    }

    private static byte[] join(final byte[]... parts) throws IOException {
        final var joined = new ByteArrayOutputStream();
        for (final var part : parts) {
            joined.write(part);
        }
        return joined.toByteArray();
    }

    private static byte[] xz(final byte[] content) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var xz = new XZOutputStream(bytes, new LZMA2Options())) {
            xz.write(content);
        }
        return bytes.toByteArray();
    }

    /** Writes the CRC-32 of the first block's header of 12 bytes anew. */
    private static void fixHeader(final byte[] xz) {
        System.arraycopy(crc32(Arrays.copyOfRange(xz, 12, 20)), 0, xz, 20, 4);
    }
}
