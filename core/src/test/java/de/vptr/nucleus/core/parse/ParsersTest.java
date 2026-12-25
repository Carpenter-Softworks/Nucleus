package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_BYTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_DEPTH;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_NAME;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_NUMBER;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_STRING;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_ATTRIBUTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_BYTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_DEPTH;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_NAME;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.Arrays;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonToken;

class ParsersTest {

    @ParameterizedTest
    @MethodSource
    void jsonLimit(final int limit, final IntFunction<String> document) {
        assertDoesNotThrow(() -> readJson(stream(document.apply(limit))));
        assertThrows(IOException.class, () -> readJson(stream(document.apply(limit + 1))));
    }

    static Stream<Arguments> jsonLimit() {
        return Stream.of(limit("string", MAX_JSON_STRING, size -> "[\"" + "a".repeat(size) + "\"]"),
                limit("nesting of arrays", MAX_JSON_DEPTH, size -> "[".repeat(size) + "]".repeat(size)),
                limit("nesting of objects", MAX_JSON_DEPTH, size -> "{\"a\":".repeat(size) + "0" + "}".repeat(size)),
                limit("integer", MAX_JSON_NUMBER, size -> "[" + "1".repeat(size) + "]"),
                limit("fraction", MAX_JSON_NUMBER, size -> "[0." + "1".repeat(size - 1) + "]"),
                limit("name", MAX_JSON_NAME, size -> "{\"" + "a".repeat(size) + "\":0}"));
    }

    @Test
    void jsonDocumentLimit() {
        assertDoesNotThrow(() -> readJson(padded("[", ' ', MAX_JSON_BYTES, "]")));
        assertThrows(IOException.class, () -> readJson(padded("[", ' ', MAX_JSON_BYTES + 1, "]")));
    }

    @Test
    void closingTheJsonParserClosesTheStream() throws IOException {
        final var content = new CloseRecorder("0");
        Parsers.json(content).close();
        assertEquals(1, content.closed);
    }

    @ParameterizedTest
    @MethodSource
    void xmlLimit(final int limit, final IntFunction<String> document) {
        assertDoesNotThrow(() -> readXml(stream(document.apply(limit))));
        assertThrows(XMLStreamException.class, () -> readXml(stream(document.apply(limit + 1))));
    }

    static Stream<Arguments> xmlLimit() {
        return Stream.of(limit("depth", MAX_XML_DEPTH, size -> "<a>".repeat(size) + "</a>".repeat(size)),
                limit("attributes", MAX_XML_ATTRIBUTES,
                        size -> IntStream.range(0, size).mapToObj(i -> " a" + i + "=''")
                                .collect(Collectors.joining("", "<r", "/>"))),
                limit("element name", MAX_XML_NAME, size -> "<" + "a".repeat(size) + "/>"),
                limit("attribute name", MAX_XML_NAME, size -> "<r " + "a".repeat(size) + "=''/>"),
                limit("namespace URI", MAX_XML_NAME, size -> "<r xmlns='" + "a".repeat(size) + "'/>"));
    }

    @Test
    void xmlDocumentLimit() {
        assertDoesNotThrow(() -> readXml(padded("<r>", 'a', MAX_XML_BYTES, "</r>")));
        assertThrows(XMLStreamException.class, () -> readXml(padded("<r>", 'a', MAX_XML_BYTES + 1, "</r>")));
    }

    @Test
    void xmlDocumentLimitHoldsAfterTheRoot() {
        assertThrows(XMLStreamException.class, () -> readXml(padded("<r/>", ' ', MAX_XML_BYTES + 1, "")));
    }

    @ParameterizedTest
    @ValueSource(strings = { "<!DOCTYPE r [<!ENTITY e 'x'>]><r>&e;</r>",
            "<!DOCTYPE r [<!ENTITY e SYSTEM 'file:///etc/hostname'>]><r>&e;</r>",
            "<!DOCTYPE r SYSTEM 'file:///etc/hostname'><r/>", "<!DOCTYPE r><r/>", "<r>&e;</r>", "<r a='&e;'/>" })
    void refusedXml(final String document) {
        assertThrows(XMLStreamException.class, () -> readXml(stream(document)));
    }

    @Test
    void builtInReferencesHaveNoLimitOfTheirOwn() throws XMLStreamException {
        final var count = 100_001;
        final var references = "&lt;".repeat(count);
        final var reader = Parsers.xml(stream("<r a='" + references + "'>" + references + "</r>"));
        reader.nextTag();
        assertEquals("<".repeat(count), reader.getAttributeValue(null, "a"));
        assertEquals("<".repeat(count), reader.getElementText());
    }

    @Test
    void xincludeIsAnOrdinaryElement() throws XMLStreamException {
        final var reader = Parsers.xml(stream("<r xmlns:xi='http://www.w3.org/2001/XInclude'>"
                + "<xi:include href='file:///etc/hostname' parse='text'/></r>"));
        reader.nextTag();
        reader.nextTag();
        assertEquals("http://www.w3.org/2001/XInclude", reader.getNamespaceURI());
        assertEquals("include", reader.getLocalName());
        assertEquals(XMLStreamConstants.END_ELEMENT, reader.next());
    }

    @Test
    void closingTheXmlReaderLeavesTheStreamOpen() throws XMLStreamException {
        final var content = new CloseRecorder("<r/>");
        final var reader = Parsers.xml(content);
        reader.nextTag();
        reader.close();
        assertEquals(0, content.closed);
    }

    private static Arguments limit(final String name, final int limit, final IntFunction<String> document) {
        return arguments(Named.of(name, limit), document);
    }

    private static InputStream stream(final String content) {
        return new ByteArrayInputStream(content.getBytes(UTF_8));
    }

    /** A document of the given size, made as it is read. */
    private static InputStream padded(final String start, final char filler, final long size, final String end) {
        final var padding = new InputStream() {
            private long left = size - start.length() - end.length();

            @Override
            public int read() {
                final var one = new byte[1];
                return this.read(one, 0, 1) < 0 ? -1 : one[0];
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) {
                if (this.left == 0) {
                    return -1;
                }
                final var count = (int) Math.min(length, this.left);
                Arrays.fill(buffer, offset, offset + count, (byte) filler);
                this.left -= count;
                return count;
            }
        };
        return new SequenceInputStream(new SequenceInputStream(stream(start), padding), stream(end));
    }

    /** Reads every token, and every string. */
    private static void readJson(final InputStream content) throws IOException {
        try (var parser = Parsers.json(content)) {
            for (var token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token == JsonToken.VALUE_STRING) {
                    parser.getText();
                }
            }
        }
    }

    private static void readXml(final InputStream content) throws XMLStreamException {
        final var reader = Parsers.xml(content);
        readAll(reader);
        reader.close();
    }

    private static void readAll(final XMLStreamReader reader) throws XMLStreamException {
        while (reader.hasNext()) {
            reader.next();
        }
    }

    private static final class CloseRecorder extends ByteArrayInputStream {
        private int closed;

        CloseRecorder(final String content) {
            super(content.getBytes(UTF_8));
        }

        @Override
        public void close() {
            this.closed++;
        }
    }
}
