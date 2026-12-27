package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_BYTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_DEPTH;
import static de.vptr.nucleus.core.parse.ParsersTest.failing;
import static de.vptr.nucleus.core.parse.ParsersTest.padded;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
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
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RewrittenXmlTest {

    private static final String DECLARATION = "<?xml version='1.0' encoding='UTF-8'?>\n";
    private static final RewrittenXml.Edits UNCHANGED = (_, attributes) -> Optional.of(attributes);

    @ParameterizedTest
    @ValueSource(strings = { "<r a='1&#9;2&#10;3&#13;4'/>", "<r a='1\t2\r\n3\r4\n5'/>",
            "<r>1&#9;2&#10;3&#13;4\t5\r\n6\r7\n8</r>", "<r a='&quot;&apos;' b=\"'\" c='\"'>\"'</r>",
            "<r a='&amp;&lt;&gt;>'>&amp;&lt;&gt;>]]&gt;&amp;amp;</r>", "<r a='é€𝄞&#x1D11E;'>é€𝄞&#x1D11E;</r>",
            "<r><![CDATA[<a>&amp;]]>\r\n<![CDATA[\r]]></r>", "<r z='1' a='2' m='3'/>",
            "<r><a><b c='d'>e</b></a> f <a/></r>", "<r></r>", "<r> </r>", "<r><![CDATA[]]></r>", "<r><!--c--></r>",
            "<p:r xmlns:p='u' xmlns='d' p:a='1' :b='2' xml:space='preserve'><:x/><y:/><p:a:b/></p:r>",
            "<?xml version='1.0' encoding='ISO-8859-1'?><r a='e'/>", "<r><?a  x  ?><?b?><?c ??></r>",
            "<?a?><r/><?b c?>\n<!--d-->\n" })
    void keepsWhatParsersRead(final String document) throws IOException {
        assertEquals(events(document), events(rewritten(document, UNCHANGED)));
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
        final RewrittenXml.Edits edits = (path, attributes) -> {
            final var changed = new LinkedHashMap<>(attributes);
            switch (path) {
                case "r/change" -> changed.put("b", "<new\n>");
                case "r/remove" -> changed.remove("a");
                case "r/add" -> changed.put("z", "3");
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
        final var paths = new ArrayList<String>();
        final RewrittenXml.Edits edits = (path, attributes) -> {
            paths.add(path);
            return path.endsWith("/out") ? Optional.empty() : Optional.of(attributes);
        };
        assertEquals(DECLARATION + "<r><a><b/>t</a><a/></r>",
                rewritten("<r><a><out x='1'>y<c><out/></c><?d e?><!--f--></out><b/>t</a><a><out/></a></r>", edits));
        assertEquals(List.of("r", "r/a", "r/a/out", "r/a/b", "r/a", "r/a/out"), paths);
    }

    @Test
    void leavesOutTheRoot() throws IOException {
        assertEquals(DECLARATION + "<?a?>\n<?b?>\n", rewritten("<?a?><r><s/></r><?b?>", (_, _) -> Optional.empty()));
    }

    @Test
    void givesThePathsAndAttributesInOrder() throws IOException {
        final var seen = new ArrayList<String>();
        rewritten("<p:repository b='1' p:a='2'><children><child/><child/></children><units/></p:repository>",
                (path, attributes) -> {
                    seen.add(path + attributes);
                    assertThrows(UnsupportedOperationException.class, () -> attributes.put("c", "3"));
                    return Optional.of(Map.of());
                });
        assertEquals(List.of("p:repository{b=1, p:a=2}", "p:repository/children{}", "p:repository/children/child{}",
                "p:repository/children/child{}", "p:repository/units{}"), seen);
    }

    @ParameterizedTest
    @ValueSource(strings = { "<!DOCTYPE r><r/>", "<?xml version='1.1'?><r/>", "<r>&e;</r>", "<r></s>", "<r>", "",
            "<r/>text", "<r/><s/>", "<r></r><", "<r/><!--", "<r/><?a", "<r/><![CDATA[ ]]>" })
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
                new RewrittenXml(stream("<r>".repeat(depth) + "</r>".repeat(depth)), (_, _) -> Optional.empty())) {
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
        try (var rewritten = new RewrittenXml(stream("<r/>"), (_, _) -> {
            throw failure;
        })) {
            assertSame(failure, assertThrows(IOException.class, rewritten::readAllBytes));
            assertThrows(IOException.class, rewritten::read);
        }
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

    /** The declaration is all that is added to this document, so its own limit is not what refuses it. */
    @Test
    void givesOutAsManyBytesAsAllowedAndNoMore() throws IOException {
        final var size = MAX_XML_BYTES - DECLARATION.getBytes(ISO_8859_1).length;
        try (var rewritten = new RewrittenXml(padded("<r>", "a", size, "</r>"), UNCHANGED)) {
            assertEquals(MAX_XML_BYTES, rewritten.transferTo(OutputStream.nullOutputStream()));
        }
        try (var rewritten = new RewrittenXml(padded("<r>", "a", size + 1, "</r>"), UNCHANGED)) {
            final var refusal = assertThrows(RefusedDocumentException.class,
                    () -> rewritten.transferTo(OutputStream.nullOutputStream()));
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
        assertEquals("The document was refused or closed before", later.getMessage());
        return refusal;
    }

    private static String rewritten(final String document, final RewrittenXml.Edits edits) throws IOException {
        try (var rewritten = new RewrittenXml(stream(document), edits)) {
            return new String(rewritten.readAllBytes(), UTF_8);
        }
    }

    private static InputStream stream(final String content) {
        return new ByteArrayInputStream(content.getBytes(UTF_8));
    }

    /** What the parser reports: elements with their attributes in order, text and processing instructions. */
    private static List<String> events(final String document) throws IOException {
        return Parsers.xml(document.getBytes(document.contains("ISO-8859-1") ? ISO_8859_1 : UTF_8), reader -> {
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
