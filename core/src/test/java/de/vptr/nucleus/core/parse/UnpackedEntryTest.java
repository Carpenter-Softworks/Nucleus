package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.ParsersTest.failing;
import static de.vptr.nucleus.core.parse.Zips.directory;
import static de.vptr.nucleus.core.parse.Zips.numbered;
import static de.vptr.nucleus.core.parse.Zips.renamed;
import static de.vptr.nucleus.core.parse.Zips.wrongChecksum;
import static de.vptr.nucleus.core.parse.Zips.zip;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.SequenceInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.ZipException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class UnpackedEntryTest {

    private static final String CONTENT = "<repository>some content</repository>";
    private static final Map.Entry<String, String> WANTED = Map.entry("content.xml", CONTENT);
    private static final Map.Entry<String, String> OTHER = Map.entry("other", "other content");

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void givesTheEntryWhereverItStands(final int place) throws IOException {
        final var entries = new ArrayList<>(List.of(OTHER, Map.entry("content.xml.asc", "signature")));
        entries.add(place, WANTED);
        try (var entry = entry(zip(entries))) {
            assertEquals(CONTENT, new String(entry.readAllBytes(), ISO_8859_1));
            assertEquals(-1, entry.read());
        }
    }

    @Test
    void givesAnEmptyEntry() throws IOException {
        try (var entry = entry(zip(List.of(Map.entry("content.xml", ""), OTHER)))) {
            assertEquals(-1, entry.read());
        }
    }

    @Test
    void refusesAnArchiveWithoutTheEntry() throws IOException {
        assertMissing(zip(List.of(OTHER, Map.entry("Content.xml", CONTENT))));
        assertMissing(zip(List.of(OTHER)));
    }

    @Test
    void refusesWhatIsNoZip() {
        final var entry = entry(CONTENT.getBytes(ISO_8859_1));
        assertEquals("Not a ZIP, or no entry in it",
                assertThrows(RefusedDocumentException.class, entry::read).getMessage());
        assertFailed(entry);
    }

    @ParameterizedTest
    @MethodSource
    void failsInsteadOfEnding(final Class<IOException> type, final byte[] archive) throws IOException {
        final var entry = entry(archive);
        assertArrayEquals(CONTENT.getBytes(ISO_8859_1), entry.readNBytes(CONTENT.length()));
        assertThrows(type, entry::read);
        assertFailed(entry);
    }

    static Stream<Arguments> failsInsteadOfEnding() throws IOException {
        final var two = List.of(WANTED, OTHER);
        final var inner = new String(zip(two), ISO_8859_1);
        final var seventeen = new ArrayList<>(List.of(WANTED));
        seventeen.addAll(numbered(ArchiveReader.MAX_ENTRIES));
        return Stream.of(
                // The second header's name starts like the first one's, and ends up equal to it.
                Arguments.of(RefusedDocumentException.class,
                        renamed(zip(List.of(WANTED, Map.entry("xontent.xml", ""))), 1, 'c')),
                Arguments.of(RefusedDocumentException.class,
                        renamed(zip(List.of(WANTED, Map.entry("a", ""), Map.entry("b", ""))), 2, 'a')),
                Arguments.of(RefusedDocumentException.class, zip(seventeen)),
                Arguments.of(RefusedDocumentException.class, zip(List.of(WANTED, Map.entry("inner.jar", inner)))),
                Arguments.of(ZipException.class, wrongChecksum(zip(two), 0)),
                Arguments.of(ZipException.class, wrongChecksum(zip(two), 1)));
    }

    @Test
    void readsNothingBeforeItIsRead() throws IOException {
        final var archive = new CloseRecorder(zip(List.of(WANTED)));
        final var size = archive.available();
        final var entry = new UnpackedEntry(archive, "content.xml");
        entry.close();
        entry.close();
        assertEquals(size, archive.available());
        assertEquals(1, archive.closed);
        assertFailed(entry);
    }

    @Test
    void closingEarlyClosesTheArchiveAndReadsNoMore() throws IOException {
        final var content = new byte[100_000];
        new Random(1).nextBytes(content);
        final var archive = new CloseRecorder(zip(List.of(Map.entry("content.xml", new String(content, ISO_8859_1)))));
        final var entry = new UnpackedEntry(archive, "content.xml");
        assertEquals(Byte.toUnsignedInt(content[0]), entry.read());
        final var left = archive.available();
        assertTrue(left > 0, () -> "left " + left);
        entry.close();
        entry.close();
        assertEquals(left, archive.available());
        assertEquals(1, archive.closed);
        assertFailed(entry);
    }

    @ParameterizedTest
    @MethodSource
    void passesOnTheFailureOfTheArchive(final IOException failure, final int cut) throws IOException {
        final var archive = zip(List.of(OTHER, WANTED, Map.entry("last", "")));
        final var start = new ByteArrayInputStream(Arrays.copyOf(archive, cut));
        try (var entry = new UnpackedEntry(new SequenceInputStream(start, failing(failure)), "content.xml")) {
            assertSame(failure, assertThrows(IOException.class, entry::readAllBytes));
            assertFailed(entry);
        }
    }

    /**
     * At each cut: nothing read yet, in a header, in data and between two entries, before the entry, inside it and
     * after it, and in the directory. The JDK takes an {@code EOFException} at the start of a header for the end of the
     * archive.
     */
    static Stream<Arguments> passesOnTheFailureOfTheArchive() throws IOException {
        final var archive = zip(List.of(OTHER, WANTED, Map.entry("last", "")));
        final var text = new String(archive, ISO_8859_1);
        final var second = text.indexOf("PK\3\4", 1);
        final var third = text.indexOf("PK\3\4", second + 1);
        final var cuts =
                List.of(0, 10, second, second + 45, third, third + 10, directory(archive), directory(archive) + 40);
        return Stream.<IOException>of(new InterruptedIOException("Interrupted"), new EOFException("Cut"))
                .flatMap(failure -> cuts.stream().map(cut -> Arguments.of(failure, cut)));
    }

    /** What an adapter does with an archive that holds a document. */
    @Test
    void rewritesDocumentInsideArchive() throws IOException {
        try (var entry = rewritten(zip(List.of(WANTED, OTHER)))) {
            assertEquals("<?xml version='1.0' encoding='UTF-8'?>\n<repository new=\"1\">some content</repository>",
                    new String(entry.readAllBytes(), ISO_8859_1));
        }
        final var twice = renamed(zip(List.of(WANTED, Map.entry("xontent.xml", ""))), 1, 'c');
        try (var entry = rewritten(twice)) {
            assertEquals("Two entries of the same name",
                    assertThrows(RefusedDocumentException.class, entry::readAllBytes).getMessage());
        }
    }

    @Test
    void givesTheDocumentToTheXmlReader() throws IOException {
        try (var entry = entry(zip(List.of(WANTED)))) {
            assertEquals("repository", Parsers.xml(entry, reader -> {
                reader.nextTag();
                return reader.getLocalName();
            }));
        }
    }

    @Test
    void readsByteByByteAsInBlocks() throws IOException {
        final var content = "aÿ\0".repeat(5000);
        final var archive = zip(List.of(Map.entry("content.xml", content), OTHER));
        final var bytes = new ByteArrayOutputStream();
        try (var entry = entry(archive)) {
            for (var next = entry.read(); next >= 0; next = entry.read()) {
                bytes.write(next);
            }
            assertEquals(-1, entry.read(new byte[10], 0, 10));
        }
        assertArrayEquals(content.getBytes(ISO_8859_1), bytes.toByteArray());
        try (var entry = entry(archive)) {
            assertArrayEquals(bytes.toByteArray(), entry.readNBytes(1 << 20));
        }
    }

    private static void assertMissing(final byte[] archive) {
        final var entry = entry(archive);
        assertEquals("The archive lacks the entry that was asked for",
                assertThrows(RefusedDocumentException.class, entry::read).getMessage());
        assertFailed(entry);
    }

    private static void assertFailed(final InputStream entry) {
        for (var i = 0; i < 2; i++) {
            assertEquals("The stream failed or was closed before",
                    assertThrows(IOException.class, entry::read).getMessage());
        }
    }

    /** The document of the archive, with an attribute added, packed anew and read from that archive. */
    private static UnpackedEntry rewritten(final byte[] archive) {
        final var document = new RewrittenXml(entry(archive), (_, _, _) -> Optional.of(Map.of("new", "1")));
        return new UnpackedEntry(new PackedEntry("content.xml", document, 1 << 20), "content.xml");
    }

    private static UnpackedEntry entry(final byte[] archive) {
        return new UnpackedEntry(new ByteArrayInputStream(archive), "content.xml");
    }
}
