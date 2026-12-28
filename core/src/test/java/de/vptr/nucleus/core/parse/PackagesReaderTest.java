package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Gzips.gzip;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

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
                assertThrows(RefusedDocumentException.class, () -> PackagesReader.read(content, (name, sha256) -> {
                })).getMessage());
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

                assertSame(thrown, assertThrows(IOException.class, () -> PackagesReader.read(stream, (a, b) -> {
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

        assertSame(thrown, assertThrows(IOException.class, () -> PackagesReader.read(stream, (a, b) -> {
        })));
    }

    @Test
    void passesOnWhatTheStreamThrowsBehindRefusal() throws IOException {
        final var thrown = new IOException("stalled");
        final var stream = new SequenceInputStream(new ByteArrayInputStream("BZh9".getBytes(UTF_8)), failing(thrown));

        assertSame(thrown, assertThrows(IOException.class, () -> PackagesReader.read(stream, (a, b) -> {
        })));
    }

    @Test
    void passesOnWhatTheConsumerThrowsAndClosesTheStream() throws IOException {
        final var thrown = new IllegalStateException("full");
        for (final var content : kinds().toList()) {
            final var stream = new CloseRecorder(content);

            assertSame(thrown,
                    assertThrows(IllegalStateException.class, () -> PackagesReader.read(stream, (name, sha256) -> {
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
        PackagesReader.read(content, (filename, sha256) -> listed.add(filename + " " + sha256));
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
    private static InputStream xs(final long length) {
        return new InputStream() {
            private long left = length;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int wanted) {
                if (this.left == 0) {
                    return -1;
                }
                final var count = (int) Math.min(wanted, this.left);
                Arrays.fill(buffer, offset, offset + count, (byte) 'x');
                this.left -= count;
                return count;
            }
        };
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
        final var crc = new CRC32();
        crc.update(xz, 12, 8);
        for (var i = 0; i < 4; i++) {
            xz[20 + i] = (byte) (crc.getValue() >>> (8 * i));
        }
    }
}
