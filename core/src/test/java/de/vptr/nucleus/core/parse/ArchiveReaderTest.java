package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ArchiveReaderTest {

    private static final List<Map.Entry<String, String>> ENTRIES = List.of(Map.entry("content.xml", "<repository/>"),
            Map.entry("short", "PK"), Map.entry("empty", ""), Map.entry("dir/", ""), Map.entry("last", "PK\3\5 more"));

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 1000 })
    void givesEveryEntryHoweverMuchOfTheOneBeforeWasRead(final int read) throws IOException {
        try (var archive = reader(zip(ENTRIES))) {
            for (final var entry : ENTRIES) {
                assertEquals(Optional.of(entry.getKey()), archive.next());
                final var expected = entry.getValue().getBytes(ISO_8859_1);
                assertArrayEquals(Arrays.copyOf(expected, Math.min(read, expected.length)),
                        archive.content().readNBytes(read));
            }
            assertEquals(Optional.empty(), archive.next());
            assertEquals(-1, archive.content().read());
        }
    }

    @Test
    void closingTheContentLeavesTheArchiveUsable() throws IOException {
        try (var archive = reader(zip(ENTRIES))) {
            assertEquals(Optional.of("content.xml"), archive.next());
            try (var content = archive.content()) {
                assertEquals('<', content.read());
            }
            assertEquals(Optional.of("short"), archive.next());
            assertArrayEquals(new byte[] { 'P', 'K' }, archive.content().readAllBytes());
        }
    }

    @Test
    void readsEveryByteAsUnsigned() throws IOException {
        try (var archive = reader(zip(List.of(Map.entry("a", "ÿ"))))) {
            archive.next();
            assertEquals(0xff, archive.content().read());
        }
    }

    @Test
    void contentEndsWithItsEntry() throws IOException {
        try (var archive = reader(zip(ENTRIES))) {
            archive.next();
            final var first = archive.content();
            archive.next();
            assertThrows(IOException.class, first::read);
            assertArrayEquals(new byte[] { 'P', 'K' }, archive.content().readAllBytes());
        }
    }

    @Test
    void closesTheGivenStream() throws IOException {
        final var content = new CloseRecorder(new byte[0]);
        new ArchiveReader(content).close();
        assertEquals(1, content.closed);
    }

    @Test
    void staysAtTheEnd() throws IOException {
        final var first = zip(List.of(Map.entry("a", "")));
        final var bytes = new ByteArrayOutputStream();
        bytes.write(first, 0, directory(first));
        bytes.write(new byte[30]);
        bytes.write(zip(List.of(Map.entry("b", ""))));
        try (var archive = reader(bytes.toByteArray())) {
            assertEquals(Optional.of("a"), archive.next());
            assertEquals(Optional.empty(), archive.next());
            assertEquals(Optional.empty(), archive.next());
        }
    }

    @Test
    void passesExactlyTheEntriesAllowed() throws IOException {
        try (var archive = reader(zip(numbered(ArchiveReader.MAX_ENTRIES)))) {
            for (var i = 0; i < ArchiveReader.MAX_ENTRIES; i++) {
                assertEquals(Optional.of(Integer.toString(i)), archive.next());
            }
            assertEquals(Optional.empty(), archive.next());
        }
    }

    @Test
    void refusesOneEntryMore() throws IOException {
        try (var archive = reader(zip(numbered(ArchiveReader.MAX_ENTRIES + 1)))) {
            for (var i = 0; i < ArchiveReader.MAX_ENTRIES; i++) {
                archive.next();
            }
            assertEquals("More than 16 entries",
                    assertThrows(RefusedDocumentException.class, archive::next).getMessage());
            assertBroken(archive);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void passesExactlyTheBytesAllowed(final boolean read) throws IOException {
        try (var archive = reader(zeros(ArchiveReader.MAX_BYTES))) {
            for (var i = 0; i < 2; i++) {
                archive.next();
                if (read) {
                    archive.content().transferTo(OutputStream.nullOutputStream());
                }
            }
            assertEquals(Optional.empty(), archive.next());
        }
    }

    @Test
    void refusesOneByteMoreWhenRead() throws IOException {
        try (var archive = reader(zeros(ArchiveReader.MAX_BYTES + 1))) {
            archive.next();
            archive.content().transferTo(OutputStream.nullOutputStream());
            archive.next();
            assertUnpackedTooLarge(assertThrows(RefusedDocumentException.class,
                    () -> archive.content().transferTo(OutputStream.nullOutputStream())));
            assertBroken(archive);
        }
    }

    @Test
    void refusesOneByteMoreWhenSkipped() throws IOException {
        try (var archive = reader(zeros(ArchiveReader.MAX_BYTES + 1))) {
            archive.next();
            archive.next();
            assertUnpackedTooLarge(assertThrows(RefusedDocumentException.class, archive::next));
            assertBroken(archive);
        }
    }

    /** Each empty block is five bytes of input and unpacks to nothing. */
    @Test
    void refusesMoreInputThanAllowedThatUnpacksToNothing() throws IOException {
        // A local header for the entry "a", deflated, its sizes to follow the data.
        final var header = "PK\3\4\24\0\10\0\10\0" + "\0".repeat(16) + "\1\0\0\0a";
        final var input = ParsersTest.padded(header, "\0\0\0\377\377", ArchiveReader.MAX_BYTES + 100, "");
        try (var archive = new ArchiveReader(input)) {
            assertEquals("An archive larger than the " + ArchiveReader.MAX_BYTES + " bytes allowed",
                    assertThrows(RefusedDocumentException.class, archive::next).getMessage());
            assertBroken(archive);
        }
    }

    @Test
    void refusesWrongChecksumForGood() throws IOException {
        final var bytes = zip(List.of(Map.entry("a", "some content"), Map.entry("b", "")));
        // The first byte of the checksum that follows the first entry's data.
        bytes[new String(bytes, ISO_8859_1).indexOf("PK\7\10") + 4]++;
        try (var archive = reader(bytes)) {
            archive.next();
            final var content = archive.content();
            assertThrows(ZipException.class, content::readAllBytes);
            assertThrows(IOException.class, content::read);
            assertBroken(archive);
        }
    }

    @Test
    void refusesTwoEntriesOfTheSameName() throws IOException {
        final var bytes = zip(List.of(Map.entry("a", ""), Map.entry("b", "")));
        // ZipOutputStream refuses to write them, so the name in the second local header is patched. It is found by its
        // place: at some times of day a header's time holds the letter too.
        final var name = new String(bytes, ISO_8859_1).indexOf("PK\3\4", 1) + ZipEntry.LOCHDR;
        bytes[name] = 'a';
        try (var archive = reader(bytes)) {
            assertEquals(Optional.of("a"), archive.next());
            final var first = archive.content();
            assertEquals("Two entries of the same name",
                    assertThrows(RefusedDocumentException.class, archive::next).getMessage());
            // Nor from a stream handed out before, which still holds what was looked at for a nested ZIP.
            assertThrows(IOException.class, first::read);
            assertBroken(archive);
        }
    }

    @Test
    void refusesAnArchiveInside() throws IOException {
        final var inner = new String(zip(ENTRIES), ISO_8859_1);
        try (var archive = reader(zip(List.of(Map.entry("inner.jar", inner))))) {
            assertEquals("An archive inside the archive",
                    assertThrows(RefusedDocumentException.class, archive::next).getMessage());
            assertBroken(archive);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "<?xml version=\"1.0\"?><repository/>", "PK\5\6\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0" })
    void refusesWhatHasNoEntry(final String input) throws IOException {
        try (var archive = reader(input.getBytes(ISO_8859_1))) {
            assertEquals("Not a ZIP, or no entry in it",
                    assertThrows(RefusedDocumentException.class, archive::next).getMessage());
        }
    }

    @Test
    void refusesAnEntryCutOff() throws IOException {
        final var bytes = zip(List.of(Map.entry("a", "some content, long enough to be cut in the middle")));
        try (var archive = reader(Arrays.copyOf(bytes, directory(bytes) - 30))) {
            archive.next();
            assertThrows(IOException.class, () -> archive.content().readAllBytes());
        }
    }

    @Test
    void refusesNamesThatAreNotUtf8() throws IOException {
        final var bytes = zip(List.of(Map.entry("a", "")));
        // The name follows the local header. At some times of day the header's time holds the letter too.
        bytes[ZipEntry.LOCHDR] = (byte) 0xff;
        try (var archive = reader(bytes)) {
            assertThrows(ZipException.class, archive::next);
        }
    }

    private static void assertUnpackedTooLarge(final RefusedDocumentException refusal) {
        assertEquals("An archive's unpacked content larger than the " + ArchiveReader.MAX_BYTES + " bytes allowed",
                refusal.getMessage());
    }

    /** After a refusal, nothing more comes out. */
    private static void assertBroken(final ArchiveReader archive) {
        assertThrows(IOException.class, archive::next);
        assertThrows(IOException.class, () -> archive.content().read());
        assertThrows(IOException.class, archive::next);
    }

    private static ArchiveReader reader(final byte[] bytes) {
        return new ArchiveReader(new ByteArrayInputStream(bytes));
    }

    private static List<Map.Entry<String, String>> numbered(final int count) {
        final var entries = new ArrayList<Map.Entry<String, String>>();
        for (var i = 0; i < count; i++) {
            entries.add(Map.entry(Integer.toString(i), ""));
        }
        return entries;
    }

    /** Where the directory at the end starts. */
    private static int directory(final byte[] zip) {
        return new String(zip, ISO_8859_1).indexOf("PK\1\2");
    }

    private static byte[] zip(final List<Map.Entry<String, String>> entries) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (final var entry : entries) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(ISO_8859_1));
            }
        }
        return bytes.toByteArray();
    }

    /** A ZIP of two entries that unpack to this many zeros together. */
    private static byte[] zeros(final long total) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        final var chunk = new byte[1 << 16];
        try (var zip = new ZipOutputStream(bytes)) {
            for (final var part : Map.of("a", total / 2, "b", total - total / 2).entrySet()) {
                zip.putNextEntry(new ZipEntry(part.getKey()));
                for (var left = part.getValue(); left > 0; left -= chunk.length) {
                    zip.write(chunk, 0, (int) Math.min(left, chunk.length));
                }
            }
        }
        return bytes.toByteArray();
    }
}
