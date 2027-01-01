package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_BYTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_DEPTH;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_NAME;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_NUMBER;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_STRING;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_ATTRIBUTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_BYTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_DEPTH;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_ITEM;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_NAME;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_NAMES;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_16;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonToken;
import com.sun.net.httpserver.HttpServer;

import de.vptr.nucleus.core.upstream.BrokenBodyException;

@SuppressWarnings("PMD.TooManyMethods") // one test for each limit and each refusal, and their helpers
class ParsersTest {

    private static final String NOT_WELL_FORMED = "XML that is not well-formed";
    private static final Parsers.Reading<String> NOTHING = _ -> "";
    static final String JSON_NOT_WELL_FORMED = "JSON that is not well-formed";
    static final String STRING_TOO_LONG = "A string longer than the " + MAX_JSON_STRING + " characters allowed";
    private static final String NAME_TOO_LONG = "A name longer than the " + MAX_JSON_NAME + " characters allowed";
    private static final String NOT_UTF_8 = "JSON that is not valid UTF-8";

    @ParameterizedTest
    @MethodSource
    void jsonLimit(final int limit, final IntFunction<String> document, final String text) {
        assertDoesNotThrow(() -> readJson(stream(document.apply(limit))));
        assertRefused(text, () -> readJson(stream(document.apply(limit + 1))));
    }

    static Stream<Arguments> jsonLimit() {
        final var nesting = "Objects and arrays nested deeper than the " + MAX_JSON_DEPTH + " allowed";
        final var number = "A number longer than the " + MAX_JSON_NUMBER + " digits allowed";
        return Stream.of(limit("string", MAX_JSON_STRING, size -> "[\"" + "a".repeat(size) + "\"]", STRING_TOO_LONG),
                limit("nesting of arrays", MAX_JSON_DEPTH, size -> "[".repeat(size) + "]".repeat(size), nesting),
                limit("nesting of objects", MAX_JSON_DEPTH, size -> "{\"a\":".repeat(size) + "0" + "}".repeat(size),
                        nesting),
                limit("integer", MAX_JSON_NUMBER, size -> "[" + "1".repeat(size) + "]", number),
                limit("fraction", MAX_JSON_NUMBER, size -> "[1." + "1".repeat(size - 1) + "]", number),
                // A leading 0 is not counted.
                limit("fraction below one", MAX_JSON_NUMBER, size -> "[0." + "1".repeat(size) + "]", number),
                limit("name", MAX_JSON_NAME, size -> "{\"" + "a".repeat(size) + "\":0}", NAME_TOO_LONG),
                limit("name of three-byte characters", MAX_JSON_NAME, size -> "{\"" + "€".repeat(size) + "\":0}",
                        NAME_TOO_LONG));
    }

    @ParameterizedTest
    @MethodSource
    void refusedJson(final byte[] document, final String text) {
        assertRefused(text, () -> readJson(new ByteArrayInputStream(document)));
    }

    static Stream<Arguments> refusedJson() {
        return Stream.of(refusal("invalid UTF-8", new byte[] { '"', (byte) 0xff, '"' }, NOT_UTF_8),
                refusal("surrogate in UTF-8", new byte[] { '"', (byte) 0xed, (byte) 0xa0, (byte) 0x80, '"' },
                        NOT_UTF_8),
                refusal("a character cut off at the end", new byte[] { '"', (byte) 0xe2 }, NOT_UTF_8),
                refusal("UTF-16", "[1]".getBytes(UTF_16LE), JSON_NOT_WELL_FORMED),
                refusal("byte order mark", "\ufeff[1]".getBytes(UTF_8), JSON_NOT_WELL_FORMED),
                refusal("malformed", "{\"a\":secret}".getBytes(UTF_8), JSON_NOT_WELL_FORMED),
                refusal("ends in an array", "[1,".getBytes(UTF_8), JSON_NOT_WELL_FORMED),
                refusal("ends in a string", "\"secret".getBytes(UTF_8), JSON_NOT_WELL_FORMED),
                // A name has its own limit, which a longer string's does not hide.
                refusal("name longer than a string may be",
                        ("{\"" + "a".repeat(2 * MAX_JSON_STRING) + "\":0}").getBytes(UTF_8), NAME_TOO_LONG),
                // A number of so many digits meets the string limit first.
                refusal("integer longer than a string may be",
                        ("[" + "1".repeat(2 * MAX_JSON_STRING) + "]").getBytes(UTF_8), STRING_TOO_LONG));
    }

    /** readJson asks for a string by getText, so this asks the other way. */
    @Test
    void stringLimitHoldsForTextCharacters() throws IOException {
        try (var parser = Parsers.json(stream("\"" + "a".repeat(MAX_JSON_STRING) + "\""))) {
            parser.nextToken();
            assertDoesNotThrow(parser::getTextCharacters);
            assertEquals(MAX_JSON_STRING, parser.getTextLength());
        }
        try (var parser = Parsers.json(stream("\"" + "a".repeat(MAX_JSON_STRING + 1) + "\""))) {
            parser.nextToken();
            assertRefused(STRING_TOO_LONG, parser::getTextCharacters);
        }
    }

    /** Jackson's limit on the scale of a number is one that nucleus does not set. */
    @Test
    void namesAnotherLimitOfJackson() throws IOException {
        try (var parser = Parsers.json(stream("1e1000000"))) {
            parser.nextToken();
            assertRefused("JSON beyond a limit of the reader", parser::getBigIntegerValue);
        }
    }

    @Test
    void jsonDocumentLimit() {
        assertDoesNotThrow(() -> readJson(padded("[", " ", MAX_JSON_BYTES, "]")));
        assertRefused("A document larger than the " + MAX_JSON_BYTES + " bytes allowed",
                () -> readJson(padded("[", " ", MAX_JSON_BYTES + 1, "]")));
    }

    /** Jackson's cache would give the same String for both, and keep it after the document. */
    @Test
    void jsonNamesAreNotCached() throws IOException {
        try (var parser = Parsers.json(stream("{\"a\":0,\"a\":0}"))) {
            parser.nextToken();
            final var first = parser.nextFieldName();
            parser.nextToken();
            final var second = parser.nextFieldName();
            assertEquals("a", second);
            assertNotSame(first, second);
        }
    }

    @Test
    void closingTheJsonParserClosesTheStream() throws IOException {
        final var content = new CloseRecorder("0".getBytes(UTF_8));
        Parsers.json(content).close();
        assertEquals(1, content.closed);
    }

    @ParameterizedTest
    @ValueSource(strings = { "1E400", "-0", "1.0", "0.10", "12345678901234567890123", "1e-7", "1.50E+3", "-0.0" })
    void numbersKeepTheirTextThroughTheWriter(final String number) throws IOException {
        final var out = new ByteArrayOutputStream();
        try (var parser = Parsers.json(stream(number)); var generator = Parsers.jsonWriter(out)) {
            parser.nextToken();
            generator.writeNumber(parser.getText());
        }
        assertEquals(number, out.toString(UTF_8));
    }

    @Test
    void theJsonWriterWritesEqualNamesTwice() throws IOException {
        final var out = new ByteArrayOutputStream();
        try (var generator = Parsers.jsonWriter(out)) {
            generator.writeStartObject();
            generator.writeNumberField("a", 1);
            generator.writeNumberField("a", 2);
            generator.writeEndObject();
        }
        assertEquals("{\"a\":1,\"a\":2}", out.toString(UTF_8));
    }

    @Test
    void anUnpairedSurrogateReadsBackAsWritten() throws IOException {
        final var out = new ByteArrayOutputStream();
        try (var generator = Parsers.jsonWriter(out)) {
            generator.writeString("a\ud800b");
        }
        try (var parser = Parsers.json(new ByteArrayInputStream(out.toByteArray()))) {
            parser.nextToken();
            assertEquals("a\ud800b", parser.getText());
        }
    }

    @Test
    void closingTheJsonWriterClosesTheStream() throws IOException {
        final var closed = new AtomicInteger();
        Parsers.jsonWriter(new OutputStream() {
            @Override
            public void write(final int b) {
                // Nothing is written.
            }

            @Override
            public void close() {
                closed.incrementAndGet();
            }
        }).close();
        assertEquals(1, closed.get());
    }

    @ParameterizedTest
    @MethodSource
    void xmlLimit(final int limit, final IntFunction<String> document) {
        assertDoesNotThrow(() -> readXml(stream(document.apply(limit))));
        assertThrows(XMLStreamException.class, () -> readXml(stream(document.apply(limit + 1))));
    }

    static Stream<Arguments> xmlLimit() {
        return Stream.of(limit("depth", MAX_XML_DEPTH, size -> "<a>".repeat(size) + "</a>".repeat(size)),
                limit("attributes", MAX_XML_ATTRIBUTES, size -> repeated(size, i -> " a" + i + "=''", "<r", "/>")),
                limit("element name", MAX_XML_NAME, size -> "<" + "a".repeat(size) + "/>"),
                limit("attribute name", MAX_XML_NAME, size -> "<r " + "a".repeat(size) + "=''/>"),
                limit("namespace declarations", MAX_XML_ATTRIBUTES,
                        size -> repeated(size, i -> " xmlns:a" + i + "='u'", "<r", "/>")),
                // The root's name is one of them.
                limit("different element names", MAX_XML_NAMES - 1,
                        size -> repeated(size, i -> "<a" + i + "/>", "<r>", "</r>")),
                limit("different attribute names", MAX_XML_NAMES - 1,
                        size -> repeated(size, i -> "<r a" + i + "=''/>", "<r>", "</r>")),
                limit("different element prefixes", MAX_XML_NAMES - 1,
                        size -> repeated(size, i -> "<p" + i + ":a/>", "<r>", "</r>")),
                limit("different attribute prefixes", MAX_XML_NAMES - 1,
                        size -> repeated(size, i -> "<r p" + i + ":a=''/>", "<r>", "</r>")),
                limit("different names under one prefix", MAX_XML_NAMES - 1,
                        size -> repeated(size, i -> "<r p:a" + i + "=''/>", "<r>", "</r>")),
                limit("different targets", MAX_XML_NAMES - 1, ParsersTest::targets));
    }

    @Test
    void repeatedNamesCountOnce() {
        final var document = repeated(MAX_XML_NAMES, i -> "<a b=''/><?c?>", "<r>", "</r>");
        assertDoesNotThrow(() -> readXml(stream(document)));
    }

    @Test
    void namesAreCountedByNextTag() throws XMLStreamException {
        final var within = Parsers.xml(stream(targets(MAX_XML_NAMES - 1)));
        within.nextTag();
        assertDoesNotThrow(within::nextTag);
        final var beyond = Parsers.xml(stream(targets(MAX_XML_NAMES)));
        beyond.nextTag();
        assertThrows(XMLStreamException.class, beyond::nextTag);
    }

    @Test
    void namesAreCountedByGetElementText() throws XMLStreamException {
        final var within = Parsers.xml(stream(targets(MAX_XML_NAMES - 1)));
        within.nextTag();
        assertDoesNotThrow(within::getElementText);
        final var beyond = Parsers.xml(stream(targets(MAX_XML_NAMES)));
        beyond.nextTag();
        assertThrows(XMLStreamException.class, beyond::getElementText);
    }

    @Test
    void nextTagSkipsWhatIsNoTag() throws XMLStreamException {
        final var reader = Parsers.xml(stream("<?a?><!--b--> <r> <![CDATA[ ]]><?c?><!--d--></r>"));
        assertEquals(XMLStreamConstants.START_ELEMENT, reader.nextTag());
        assertEquals(XMLStreamConstants.END_ELEMENT, reader.nextTag());
    }

    @ParameterizedTest
    @ValueSource(strings = { "<r>a</r>", "<r><![CDATA[a]]></r>" })
    void nextTagRefusesText(final String document) throws XMLStreamException {
        final var reader = Parsers.xml(stream(document));
        reader.nextTag();
        assertThrows(XMLStreamException.class, reader::nextTag);
    }

    @Test
    void elementTextJoinsItsPieces() throws XMLStreamException {
        final var reader = Parsers.xml(stream("<r>a<!--b--><![CDATA[<c>]]><?d?> &amp;</r>"));
        reader.nextTag();
        assertEquals("a<c> &", reader.getElementText());
        assertEquals(XMLStreamConstants.END_ELEMENT, reader.getEventType());
    }

    @Test
    void elementTextRefusesChildren() throws XMLStreamException {
        final var reader = Parsers.xml(stream("<r>a<b/></r>"));
        reader.nextTag();
        assertThrows(XMLStreamException.class, reader::getElementText);
    }

    @Test
    void elementTextStartsAtAnElement() throws XMLStreamException {
        final var reader = Parsers.xml(stream("<r>a</r>"));
        reader.nextTag();
        reader.next();
        assertThrows(XMLStreamException.class, reader::getElementText);
    }

    @Test
    void xmlDocumentLimit() {
        assertDoesNotThrow(() -> readXml(padded("<r>", "a", MAX_XML_BYTES, "</r>")));
        assertRefusedAsTooLarge(padded("<r>", "a", MAX_XML_BYTES + 1, "</r>"));
    }

    @Test
    void xmlDocumentLimitHoldsAfterTheRoot() {
        // Comments, since white space after the root is one item and would run into that limit first.
        assertRefusedAsTooLarge(padded("<r/>", "<!---->", MAX_XML_BYTES + 1, ""));
    }

    @ParameterizedTest
    @ValueSource(strings = { "<r a='%s'/>", "<r><!--%s--></r>", "<r><![CDATA[%s]]></r>", "<r><?a %s?></r>" })
    void xmlItemLimit(final String document) {
        // The JDK reads ahead in blocks, so the limit is not exact to the byte.
        final var margin = 1 << 16;
        assertDoesNotThrow(() -> readXml(stream(document.formatted("a".repeat(MAX_XML_ITEM - margin)))));
        assertThrows(XMLStreamException.class,
                () -> readXml(stream(document.formatted("a".repeat(MAX_XML_ITEM + margin)))));
    }

    @Test
    void elementTextLimit() throws XMLStreamException {
        final var within = Parsers.xml(stream("<r>" + "a".repeat(MAX_XML_ITEM) + "</r>"));
        within.nextTag();
        assertEquals(MAX_XML_ITEM, within.getElementText().length());
        final var beyond = Parsers.xml(stream("<r>" + "a".repeat(MAX_XML_ITEM + 1) + "</r>"));
        beyond.nextTag();
        assertThrows(XMLStreamException.class, beyond::getElementText);
    }

    @Test
    void longTextPassesInPieces() {
        assertDoesNotThrow(() -> readXml(stream("<r>" + "a".repeat(2 * MAX_XML_ITEM) + "</r>")));
    }

    @ParameterizedTest
    @ValueSource(strings = { "<!DOCTYPE r [<!ENTITY e 'x'>]><r>&e;</r>",
            "<!DOCTYPE r [<!ENTITY e SYSTEM 'file:///etc/hostname'>]><r>&e;</r>",
            "<!DOCTYPE r SYSTEM 'file:///etc/hostname'><r/>", "<!DOCTYPE r><r/>", "<r>&e;</r>", "<r a='&e;'/>",
            "<?xml version='1.1'?><r/>" })
    void refusedXml(final String document) {
        assertThrows(XMLStreamException.class, () -> readXml(stream(document)));
    }

    /** That a document is refused does not show that the JDK opened nothing before, so this counts the requests. */
    @ParameterizedTest
    @MethodSource
    void opensNoUrl(final String document, final Charset charset) throws IOException, XMLStreamException {
        final var requests = new AtomicInteger();
        final var loopback = InetAddress.getLoopbackAddress();
        final var server = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, -1);
            exchange.close();
        });
        server.start();
        try {
            final var url = "http://" + loopback.getHostAddress() + ":" + server.getAddress().getPort() + "/";
            final var bytes = document.replace("URL", url).getBytes(charset);
            // With its own settings the JDK's reader opens the URL, so a request would be seen.
            readXml(XMLInputFactory.newDefaultFactory().createXMLStreamReader(new ByteArrayInputStream(bytes)));
            assertEquals(1, requests.get());
            assertThrows(RefusedDocumentException.class, () -> Parsers.xml(bytes, NOTHING));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    static Stream<Arguments> opensNoUrl() {
        return Stream
                .of("<!DOCTYPE r SYSTEM 'URL'><r/>", "<!DOCTYPE r [<!ENTITY e SYSTEM 'URL'>]><r>&e;</r>",
                        "<!DOCTYPE r [<!ENTITY % e SYSTEM 'URL'> %e;]><r/>")
                .flatMap(document -> Stream.of(document, "<?xml version='1.1'?>" + document))
                .flatMap(document -> Stream.of(UTF_8, UTF_16).map(charset -> arguments(document, charset)));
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
        assertEquals("xi:include", reader.getLocalName());
        assertEquals(XMLStreamConstants.END_ELEMENT, reader.next());
    }

    @Test
    void closingTheXmlReaderLeavesTheStreamOpen() throws XMLStreamException {
        final var content = new CloseRecorder("<r/>".getBytes(UTF_8));
        final var reader = Parsers.xml(content);
        while (reader.hasNext()) {
            reader.next();
        }
        reader.close();
        assertEquals(0, content.closed);
    }

    @Test
    void xmlGivesTheResultOfTheReading() throws IOException {
        assertEquals("r", Parsers.xml(stream("<r><a/></r>"), reader -> {
            reader.nextTag();
            return reader.getLocalName();
        }));
        assertEquals("r", Parsers.xml("<r><a/></r>".getBytes(UTF_8), reader -> {
            reader.nextTag();
            return reader.getLocalName();
        }));
    }

    @ParameterizedTest
    @MethodSource
    void namesTheRefusal(final String document, final String text) {
        assertRefused(text, stream(document), NOTHING);
    }

    static Stream<Arguments> namesTheRefusal() {
        final var depth = MAX_XML_DEPTH + 1;
        return Stream.of(refusal("DOCTYPE", "<!DOCTYPE secret><secret/>", "A DOCTYPE, which is not read"),
                refusal("depth", "<secret>".repeat(depth) + "</secret>".repeat(depth),
                        "Elements nested deeper than the " + MAX_XML_DEPTH + " allowed"),
                refusal("attributes", repeated(MAX_XML_ATTRIBUTES + 1, i -> " secret" + i + "=''", "<r", "/>"),
                        "More than the " + MAX_XML_ATTRIBUTES + " attributes allowed on one element"),
                refusal("element name", "<" + "a".repeat(MAX_XML_NAME + 1) + "/>",
                        "A name longer than the " + MAX_XML_NAME + " characters allowed"),
                refusal("attribute name", "<r " + "a".repeat(MAX_XML_NAME + 1) + "=''/>",
                        "A name longer than the " + MAX_XML_NAME + " characters allowed"),
                refusal("different names", targets(MAX_XML_NAMES),
                        "More than the " + MAX_XML_NAMES + " different names allowed"),
                refusal("item", "<r><!--" + "a".repeat(2 * MAX_XML_ITEM) + "--></r>",
                        "One item of a document larger than the " + MAX_XML_ITEM + " bytes allowed"),
                refusal("XML 1.1", "<?xml version='1.1'?><secret/>", "XML 1.1, which is not read"),
                refusal("web page", "<!doctype html><html><body>secret<br></body></html>", NOT_WELL_FORMED),
                refusal("half a document", "<secret><a>secret", NOT_WELL_FORMED),
                refusal("empty body", "", NOT_WELL_FORMED),
                refusal("undeclared entity", "<secret>&oslash;</secret>", NOT_WELL_FORMED),
                refusal("text after the root", "<r/>secret", NOT_WELL_FORMED),
                refusal("a name like a code", "<JAXP00010006></secret>", NOT_WELL_FORMED));
    }

    @Test
    void invalidUtf8IsNotWellFormed() {
        assertRefused(NOT_WELL_FORMED, new ByteArrayInputStream(new byte[] { '<', 'r', '>', (byte) 0xff }), NOTHING);
    }

    @Test
    void refusesBytesToo() {
        final var document = "<!DOCTYPE r><r/>".getBytes(UTF_8);
        final var refusal = assertThrows(RefusedDocumentException.class, () -> Parsers.xml(document, NOTHING));
        assertEquals("A DOCTYPE, which is not read", refusal.getMessage());
    }

    @ParameterizedTest
    @MethodSource
    void passesOnTheFailureOfTheStream(final IOException failure) {
        final var document = new SequenceInputStream(stream("<r><a>text"), failing(failure));
        assertSame(failure, assertThrows(IOException.class, () -> Parsers.xml(document, NOTHING)));
    }

    static Stream<IOException> passesOnTheFailureOfTheStream() {
        return Stream.of(new BrokenBodyException("The connection was cut"), new InterruptedIOException("Interrupted"));
    }

    /** The JDK's reader takes this exception, after the root, for the end of the document. */
    @Test
    void passesOnTheFailureAfterTheRoot() {
        final var failure = new EOFException("The archive was cut");
        final var document = new SequenceInputStream(stream("<r></r>\n"), failing(failure));
        assertSame(failure, assertThrows(IOException.class, () -> Parsers.xml(document, NOTHING)));
    }

    @Test
    void readsTheSourceByteByByte() throws IOException {
        try (var source = new SourceStream(stream("é"))) {
            assertEquals(0xc3, source.read());
            assertEquals(0xa9, source.read());
            assertEquals(-1, source.read());
        }
    }

    @Test
    void keepsTheFirstFailureOfTheSource() throws IOException {
        final var first = new IOException("first");
        final var failures = new ArrayDeque<>(List.of(first, new IOException("next")));
        final var failing = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failures.remove();
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw failures.remove();
            }
        };
        try (var source = new SourceStream(failing)) {
            assertThrows(IOException.class, source::read);
            assertThrows(IOException.class, () -> source.read(new byte[1]));
            assertSame(first, assertThrows(IOException.class, source::intact));
        }
    }

    @Test
    void namesWhatTheReadingRanInto() {
        assertRefused("Expected the start or end of an element", stream("<r>secret</r>"), reader -> {
            reader.nextTag();
            return reader.nextTag();
        });
        assertRefused("Not at the start of an element", stream("<r/>"), XMLStreamReader::getElementText);
        assertRefused("Expected text only", stream("<r><secret/></r>"), ParsersTest::rootText);
        assertRefused("Text longer than the " + MAX_XML_ITEM + " characters allowed",
                stream("<r>" + "a".repeat(MAX_XML_ITEM + 1) + "</r>"), ParsersTest::rootText);
    }

    @ParameterizedTest
    @ValueSource(strings = { "<r></r><", "<r></r><secret/>", "<r></secret>" })
    void refusesDamageAfterTheReadingReturned(final String document) {
        assertRefused(NOT_WELL_FORMED, stream(document), reader -> {
            reader.nextTag();
            return "a result";
        });
    }

    /** No document reaches this with the reader's settings, so the failure is made here. */
    @Test
    void namesAnotherLimitOfTheJdk() throws XMLStreamException {
        final var location = Parsers.xml(stream("<r/>")).getLocation();
        final var failure = new XMLStreamException("JAXP00010001: secret", location);
        assertEquals("XML beyond a limit of the reader", Parsers.refusal(failure).getMessage());
    }

    /** Without the place in front of it, the code is not the JDK's. */
    @Test
    void readsNoCodeElsewhere() {
        final var failure = new XMLStreamException("JAXP00010006: secret");
        assertEquals(NOT_WELL_FORMED, Parsers.refusal(failure).getMessage());
    }

    private static Arguments refusal(final String name, final Object document, final String text) {
        return arguments(Named.of(name, document), text);
    }

    private static String rootText(final XMLStreamReader reader) throws XMLStreamException {
        reader.nextTag();
        return reader.getElementText();
    }

    private static <T> void assertRefused(final String text, final InputStream document,
            final Parsers.Reading<T> reading) {
        assertRefused(text, () -> Parsers.xml(document, reading));
    }

    static void assertRefused(final String text, final Executable reading) {
        final var refusal = assertThrows(RefusedDocumentException.class, reading);
        assertEquals(text, refusal.getMessage());
        assertNull(refusal.getCause());
    }

    /** A limit's name and value, what makes a document of a given size, and for JSON the refusal's text. */
    private static Arguments limit(final String name, final int limit, final IntFunction<String> document,
            final String... text) {
        return arguments(Stream.concat(Stream.of(Named.of(name, limit), document), Stream.of(text)).toArray());
    }

    private static String repeated(final int count, final IntFunction<String> part, final String start,
            final String end) {
        return IntStream.range(0, count).mapToObj(part).collect(Collectors.joining("", start, end));
    }

    /** An element with that many processing instructions, each with a target of its own. */
    private static String targets(final int count) {
        return repeated(count, i -> "<?a" + i + "?>", "<r>", "</r>");
    }

    static InputStream stream(final String content) {
        return new ByteArrayInputStream(content.getBytes(UTF_8));
    }

    /** A stream that fails at every read. */
    static InputStream failing(final IOException failure) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw failure;
            }
        };
    }

    /** A document of the given size, made as it is read: the filler, over and over, between start and end. */
    static InputStream padded(final String start, final String filler, final long size, final String end) {
        final var pattern = filler.getBytes(ISO_8859_1);
        final var padding = new InputStream() {
            private long left = size - start.length() - end.length();
            private int at;

            @Override
            public int read() {
                final var one = new byte[1];
                return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) {
                if (this.left == 0) {
                    return -1;
                }
                final var count = (int) Math.min(length, this.left);
                for (var i = 0; i < count; i++) {
                    buffer[offset + i] = pattern[this.at];
                    this.at = (this.at + 1) % pattern.length;
                }
                this.left -= count;
                return count;
            }
        };
        return new SequenceInputStream(
                new SequenceInputStream(new ByteArrayInputStream(start.getBytes(ISO_8859_1)), padding),
                new ByteArrayInputStream(end.getBytes(ISO_8859_1)));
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

    /** By the limit on the document, not by another one. */
    private static void assertRefusedAsTooLarge(final InputStream content) {
        assertRefused("A document larger than the " + MAX_XML_BYTES + " bytes allowed", content, NOTHING);
    }

    private static void readXml(final InputStream content) throws XMLStreamException {
        readXml(Parsers.xml(content));
    }

    private static void readXml(final XMLStreamReader reader) throws XMLStreamException {
        while (reader.hasNext()) {
            reader.next();
        }
        reader.close();
    }
}
