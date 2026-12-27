package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_BYTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_DEPTH;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_ITEM;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_NAME;
import static de.vptr.nucleus.core.parse.ParsersTest.failing;
import static de.vptr.nucleus.core.parse.ParsersTest.padded;
import static de.vptr.nucleus.core.parse.ParsersTest.stream;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_16;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RewrittenXmlTest {

    private static final String DECLARATION = "<?xml version='1.0' encoding='UTF-8'?>\n";
    private static final RewrittenXml.Edits UNCHANGED = (_, _, attributes) -> Optional.of(attributes);

    @ParameterizedTest
    @ValueSource(strings = { "<r a='1&#9;2&#10;3&#13;4'/>", "<r a='1\t2\r\n3\r4\n5'/>",
            "<r>1&#9;2&#10;3&#13;4\t5\r\n6\r7\n8</r>", "<r a='&quot;&apos;' b=\"'\" c='\"'>\"'</r>",
            "<r a='&amp;&lt;&gt;>'>&amp;&lt;&gt;>]]&gt;&amp;amp;</r>", "<r a='é€𝄞&#x1D11E;'>é€𝄞&#x1D11E;</r>",
            "<r><![CDATA[<a>&amp;]]>\r\n<![CDATA[\r]]></r>", "<r z='1' a='2' m='3'/>",
            "<r><a><b c='d'>e</b></a> f <a/></r>", "<r></r>", "<r> </r>", "<r><![CDATA[]]></r>", "<r><!--c--></r>",
            "<p:r xmlns:p='u' xmlns='d' p:a='1' :b='2' xml:space='preserve'><:x/><y:/><p:a:b/></p:r>",
            "<r><?a  x  ?><?b?><?c ??></r>", "<?a?><r/><?b c?>\n<!--d-->\n" })
    void keepsWhatParsersRead(final String document) throws IOException {
        assertEquals(events(document), events(rewritten(document, UNCHANGED)));
    }

    @Test
    void readsOtherEncodings() throws IOException {
        final var latin = "<?xml version='1.0' encoding='ISO-8859-1'?><r a='é'>é</r>".getBytes(ISO_8859_1);
        // Java's encoder starts these with a byte order mark.
        final var wide = "<?xml version='1.0' encoding='UTF-16'?><r a='é'>é</r>".getBytes(UTF_16);
        for (final var document : List.of(latin, wide)) {
            try (var rewritten = new RewrittenXml(new ByteArrayInputStream(document), UNCHANGED)) {
                assertArrayEquals((DECLARATION + "<r a=\"é\">é</r>").getBytes(UTF_8), rewritten.readAllBytes());
            }
        }
    }

    @Test
    void keepsLongText() throws IOException {
        final var text = "a𝄞&amp;é".repeat(20_000);
        final var document = "<r a='" + text + "'>" + text + "</r>";
        assertEquals(events(document), events(rewritten(document, UNCHANGED)));
    }

    @Test
    void writesInItsOwnSpelling() throws IOException {
        final var document = """
                <?xml version="1.0"?>
                <?artifactRepository version='1.1.0'?>
                <!--dropped-->
                <repository name='&quot;a&#9;'>
                  <?inside  b ?><!--dropped--><empty></empty><other><!--dropped--></other>
                </repository>
                <?after?>
                """;
        assertEquals(DECLARATION + """
                <?artifactRepository version='1.1.0'?>
                <repository name="&quot;a&#9;">
                  <?inside b ?><empty/><other/>
                </repository><?after?>
                """, rewritten(document, UNCHANGED));
    }

    @Test
    void keepsProcessingInstructions() throws IOException {
        assertEquals(DECLARATION + "<?artifactRepository version='1.1.0'?>\n<r><?a b?></r>",
                rewritten("<?artifactRepository version='1.1.0'?><r><?a b?></r>", UNCHANGED));
    }

    @Test
    void changesAddsAndRemovesAttributes() throws IOException {
        final RewrittenXml.Edits edits = (name, _, attributes) -> {
            final var changed = new LinkedHashMap<>(attributes);
            switch (name) {
                case "change" -> changed.put("b", "<new\n>");
                case "remove" -> changed.remove("a");
                case "add" -> changed.put("z", "3");
                default -> {
                    // Stays as it is.
                }
            }
            return Optional.of(changed);
        };
        assertEquals(
                DECLARATION + "<r><change a=\"1\" b=\"&lt;new&#10;&gt;\"/><remove b=\"2\">t</remove>"
                        + "<add a=\"1\" z=\"3\"/></r>",
                rewritten("<r><change a='1' b='2'/><remove a='1' b='2'>t</remove><add a='1'/></r>", edits));
    }

    @Test
    void leavesOutAnElementAndAllInIt() throws IOException {
        final var seen = new ArrayList<String>();
        final RewrittenXml.Edits edits = (name, depth, attributes) -> {
            seen.add(name + depth);
            return "out".equals(name) ? Optional.empty() : Optional.of(attributes);
        };
        assertEquals(DECLARATION + "<r><a><b/>t</a><a/></r>",
                rewritten("<r><a><out x='1'>y<c><out/></c><?d e?><!--f--></out><b/>t</a><a><out/></a></r>", edits));
        assertEquals(List.of("r1", "a2", "out3", "b3", "a2", "out3"), seen);
    }

    @Test
    void givesTheNamesDepthsAndAttributesInOrder() throws IOException {
        final var seen = new ArrayList<String>();
        rewritten("<p:repository b='1' p:a='2'><children><child/><child/></children><units/></p:repository>",
                (name, depth, attributes) -> {
                    seen.add(name + ' ' + depth + attributes);
                    assertThrows(UnsupportedOperationException.class, () -> attributes.put("c", "3"));
                    return Optional.of(Map.of());
                });
        assertEquals(List.of("p:repository 1{b=1, p:a=2}", "children 2{}", "child 3{}", "child 3{}", "units 2{}"),
                seen);
    }

    /** A name joined from the root for every element made a small hostile document hold a core for minutes. */
    @Test
    void costsNoMoreForDeepElements() {
        final var name = "a".repeat(MAX_XML_NAME);
        final var depth = MAX_XML_DEPTH - 1;
        final var start = ('<' + name + '>').repeat(depth);
        final var end = ("</" + name + '>').repeat(depth);
        final var document = padded(start, "<a/>", start.length() + 4 * 500_000 + end.length(), end);
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            try (var rewritten = new RewrittenXml(document, UNCHANGED)) {
                rewritten.transferTo(OutputStream.nullOutputStream());
            }
        });
    }

    /** Escaping makes a quote six bytes and an ampersand five. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            <r a='%s'/>          | "
            <r><![CDATA[%s]]></r> | &
            """)
    void writesNoItemThatCouldNotBeReadAgain(final String document, final String grows) throws IOException {
        final var within = rewritten(document.formatted(grows.repeat(70_000)), UNCHANGED);
        assertDoesNotThrow(() -> Parsers.xml(within.getBytes(UTF_8), _ -> ""));
        // Within the reader's own limit on an item.
        final var beyond = document.formatted(grows.repeat(120_000));
        assertDoesNotThrow(() -> Parsers.xml(beyond.getBytes(UTF_8), _ -> ""));
        assertEquals("One item of a rewritten document larger than the " + MAX_XML_ITEM / 2 + " bytes allowed",
                assertRefused(beyond).getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "<!DOCTYPE r><r/>", "<?xml version='1.1'?><r/>", "<r>&e;</r>", "<r></s>", "<r>", "",
            "<r a='1' a='2'/>", "<r/>text", "<r/><s/>", "<r></r><", "<r/><!--", "<r/><?a", "<r/><![CDATA[ ]]>" })
    void refusesAndStaysRefused(final String document) {
        assertRefused(document);
    }

    @Test
    void refusesBeyondReaderLimits() {
        final var depth = MAX_XML_DEPTH + 1;
        assertEquals("Elements nested deeper than the " + MAX_XML_DEPTH + " allowed",
                assertRefused("<r>".repeat(depth) + "</r>".repeat(depth)).getMessage());
    }

    @Test
    void holdsLeftOutElementsToTheLimits() throws IOException {
        final var depth = MAX_XML_DEPTH + 1;
        try (var rewritten =
                new RewrittenXml(stream("<r>".repeat(depth) + "</r>".repeat(depth)), (_, _, _) -> Optional.empty())) {
            assertThrows(RefusedDocumentException.class, rewritten::readAllBytes);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "<?xml version='1.0'?>", "<r><a>text", "<r/>" })
    void passesOnTheFailureOfTheDocument(final String start) throws IOException {
        assertPassedOn(start, new InterruptedIOException("Interrupted"));
    }

    /** The JDK's reader takes this exception, after the root, for the end of the document. */
    @Test
    void passesOnTheFailureAfterTheRoot() throws IOException {
        assertPassedOn("<r></r>\n", new EOFException("The archive was cut"));
    }

    @Test
    void passesOnTheFailureOfTheEdits() throws IOException {
        final var failure = new IOException("refused");
        try (var rewritten = new RewrittenXml(stream("<r/>"), (_, _, _) -> {
            throw failure;
        })) {
            assertSame(failure, assertThrows(IOException.class, rewritten::readAllBytes));
            assertThrows(IOException.class, rewritten::read);
        }
    }

    @Test
    void passesOnTheFailureToCloseTheDocument() {
        final var failure = new IOException("Not closed");
        final var document = new FilterInputStream(stream("<r/>")) {
            @Override
            public void close() throws IOException {
                throw failure;
            }
        };
        final var rewritten = new RewrittenXml(document, UNCHANGED);
        assertSame(failure, assertThrows(IOException.class, rewritten::close));
    }

    @Test
    void readsNothingBeforeItIsRead() throws IOException {
        final var document = new CloseRecorder("<r/>".getBytes(UTF_8));
        new RewrittenXml(document, UNCHANGED).close();
        assertEquals("<r/>".length(), document.available());
        assertEquals(1, document.closed);
    }

    @Test
    void closingEarlyClosesTheDocumentAndReadsNoMore() throws IOException {
        final var document = new CloseRecorder(("<r>" + "<a/>".repeat(100_000) + "</r>").getBytes(UTF_8));
        final var size = document.available();
        final var rewritten = new RewrittenXml(document, UNCHANGED);
        assertEquals('<', rewritten.read());
        final var left = document.available();
        rewritten.close();
        rewritten.close();
        assertEquals(2, document.closed);
        assertEquals(left, document.available());
        assertTrue(size - left < 100_000, () -> "left " + left);
        assertThrows(IOException.class, rewritten::read);
    }

    @Test
    void readsByteByByteAsInBlocks() throws IOException {
        final var document = "<r a='é€𝄞'>" + "<a>é</a>".repeat(5000) + "</r>";
        final var bytes = new ByteArrayOutputStream();
        try (var rewritten = new RewrittenXml(stream(document), UNCHANGED)) {
            for (var next = rewritten.read(); next >= 0; next = rewritten.read()) {
                bytes.write(next);
            }
            assertEquals(-1, rewritten.read());
        }
        try (var rewritten = new RewrittenXml(stream(document), UNCHANGED)) {
            assertArrayEquals(bytes.toByteArray(), rewritten.readNBytes(1 << 20));
            assertEquals(-1, rewritten.read(new byte[10], 0, 10));
        }
    }

    /** Before the first part, right after the last byte of each and at the end. */
    @Test
    void readsNothingWhenNothingIsAskedFor() throws IOException {
        final var document = "<r>" + "<a/>".repeat(5000) + "</r>";
        final var block = new byte[1 << 20];
        final var bytes = new ByteArrayOutputStream();
        try (var rewritten = new RewrittenXml(stream(document), UNCHANGED)) {
            var count = 0;
            while (count >= 0) {
                bytes.write(block, 0, count);
                assertEquals(0, rewritten.read(block, 0, 0));
                count = rewritten.read(block, 0, block.length);
            }
            assertEquals(0, rewritten.read(block, 0, 0));
            assertEquals(-1, rewritten.read(block, 0, block.length));
        }
        assertEquals(DECLARATION + document, bytes.toString(UTF_8));
    }

    /** The declaration is all that is added to this document, so its own limit is not what refuses it. */
    @Test
    void givesOutAsManyBytesAsAllowedAndNoMore() throws IOException {
        final var size = MAX_XML_BYTES - DECLARATION.getBytes(ISO_8859_1).length;
        try (var rewritten = new RewrittenXml(padded("<r>", "a", size, "</r>"), UNCHANGED)) {
            assertEquals(MAX_XML_BYTES, rewritten.transferTo(OutputStream.nullOutputStream()));
        }
        try (var rewritten = new RewrittenXml(padded("<r>", "a", size + 1, "</r>"), UNCHANGED)) {
            final var block = new byte[1 << 16];
            final var given = new AtomicLong();
            final var refusal = assertThrows(RefusedDocumentException.class, () -> {
                for (var count = rewritten.read(block); count >= 0; count = rewritten.read(block)) {
                    given.addAndGet(count);
                }
            });
            assertTrue(given.get() <= MAX_XML_BYTES, () -> "gave out " + given);
            assertEquals("A rewritten document larger than the " + MAX_XML_BYTES + " bytes allowed",
                    refusal.getMessage());
            assertThrows(IOException.class, rewritten::read);
        }
    }

    private static void assertPassedOn(final String start, final IOException failure) throws IOException {
        final var document = new SequenceInputStream(stream(start), failing(failure));
        try (var rewritten = new RewrittenXml(document, UNCHANGED)) {
            assertSame(failure, assertThrows(IOException.class, rewritten::readAllBytes));
            assertThrows(IOException.class, rewritten::read);
        }
    }

    private static RefusedDocumentException assertRefused(final String document) {
        final var rewritten = new RewrittenXml(stream(document), UNCHANGED);
        final var refusal = assertThrows(RefusedDocumentException.class, rewritten::readAllBytes);
        final var later = assertThrows(IOException.class, rewritten::read);
        assertEquals("The stream failed or was closed before", later.getMessage());
        return refusal;
    }

    private static String rewritten(final String document, final RewrittenXml.Edits edits) throws IOException {
        try (var rewritten = new RewrittenXml(stream(document), edits)) {
            return new String(rewritten.readAllBytes(), UTF_8);
        }
    }

    /** What the parser reports: elements with their attributes in order, text and processing instructions. */
    private static List<String> events(final String document) throws IOException {
        return Parsers.xml(document.getBytes(UTF_8), reader -> {
            final var events = new ArrayList<String>();
            final var text = new StringBuilder();
            while (reader.hasNext()) {
                final var event = reader.next();
                if (event == XMLStreamConstants.CHARACTERS) {
                    text.append(reader.getText());
                } else if (event != XMLStreamConstants.COMMENT) {
                    if (!text.isEmpty()) {
                        events.add("text " + text);
                        text.setLength(0);
                    }
                    events.add(event(reader, event));
                }
            }
            return events;
        });
    }

    private static String event(final XMLStreamReader reader, final int event) throws XMLStreamException {
        if (event == XMLStreamConstants.PROCESSING_INSTRUCTION) {
            return "instruction " + reader.getPITarget() + '|' + reader.getPIData();
        }
        if (event == XMLStreamConstants.START_ELEMENT) {
            final var start = new StringBuilder("start ").append(reader.getLocalName());
            for (var i = 0; i < reader.getAttributeCount(); i++) {
                start.append(' ').append(reader.getAttributePrefix(i)).append('|')
                        .append(reader.getAttributeLocalName(i)).append('=').append(reader.getAttributeValue(i));
            }
            return start.toString();
        }
        return event == XMLStreamConstants.END_ELEMENT ? "end " + reader.getLocalName() : "event " + event;
    }
}
