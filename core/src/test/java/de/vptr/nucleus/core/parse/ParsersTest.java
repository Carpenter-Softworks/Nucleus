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
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.io.StringWriter;
import java.io.Writer;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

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

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.util.JsonParserDelegate;

@SuppressWarnings("PMD.TooManyMethods") // one test for each limit and each refusal, and their helpers
class ParsersTest {

    private static final String NOT_WELL_FORMED = "XML that is not well-formed";
    private static final Parsers.Reading<String> NOTHING = _ -> "";
    private static final String JSON_NOT_WELL_FORMED = "JSON that is not well-formed";
    private static final String NOT_UTF_8 = "JSON that is not valid UTF-8";

    @ParameterizedTest
    @MethodSource
    void jsonLimit(final int limit, final IntFunction<String> document, final String text) {
        assertDoesNotThrow(() -> readJson(stream(document.apply(limit))));
        assertRefusedJson(text, () -> readJson(stream(document.apply(limit + 1))));
    }

    static Stream<Arguments> jsonLimit() {
        final var string = "A string longer than the " + MAX_JSON_STRING + " characters allowed";
        final var nesting = "Objects and arrays nested deeper than the " + MAX_JSON_DEPTH + " allowed";
        final var number = "A number longer than the " + MAX_JSON_NUMBER + " digits allowed";
        final var name = "A name longer than the " + MAX_JSON_NAME + " characters allowed";
        return Stream.of(jsonCase("string", MAX_JSON_STRING, size -> "[\"" + "a".repeat(size) + "\"]", string),
                jsonCase("nesting of arrays", MAX_JSON_DEPTH, size -> "[".repeat(size) + "]".repeat(size), nesting),
                jsonCase("nesting of objects", MAX_JSON_DEPTH, size -> "{\"a\":".repeat(size) + "0" + "}".repeat(size),
                        nesting),
                jsonCase("integer", MAX_JSON_NUMBER, size -> "[" + "1".repeat(size) + "]", number),
                jsonCase("fraction", MAX_JSON_NUMBER, size -> "[1." + "1".repeat(size - 1) + "]", number),
                // A leading 0 is not counted.
                jsonCase("fraction below one", MAX_JSON_NUMBER, size -> "[0." + "1".repeat(size) + "]", number),
                jsonCase("name", MAX_JSON_NAME, size -> "{\"" + "a".repeat(size) + "\":0}", name),
                jsonCase("name of three-byte characters", MAX_JSON_NAME, size -> "{\"" + "€".repeat(size) + "\":0}",
                        name));
    }

    @ParameterizedTest
    @MethodSource
    void refusedJson(final byte[] document, final String text) {
        assertRefusedJson(text, () -> readJson(new ByteArrayInputStream(document)));
    }

    static Stream<Arguments> refusedJson() {
        return Stream.of(jsonRefusal("invalid UTF-8", new byte[] { '"', (byte) 0xff, '"' }, NOT_UTF_8),
                jsonRefusal("surrogate in UTF-8", new byte[] { '"', (byte) 0xed, (byte) 0xa0, (byte) 0x80, '"' },
                        NOT_UTF_8),
                jsonRefusal("a character cut off at the end", new byte[] { '"', (byte) 0xe2 }, NOT_UTF_8),
                jsonRefusal("UTF-16", "[1]".getBytes(UTF_16LE), JSON_NOT_WELL_FORMED),
                jsonRefusal("byte order mark", "\ufeff[1]".getBytes(UTF_8), JSON_NOT_WELL_FORMED),
                jsonRefusal("malformed", "{\"a\":secret}".getBytes(UTF_8), JSON_NOT_WELL_FORMED),
                jsonRefusal("ends in an array", "[1,".getBytes(UTF_8), JSON_NOT_WELL_FORMED),
                jsonRefusal("ends in a string", "\"secret".getBytes(UTF_8), JSON_NOT_WELL_FORMED));
    }

    /** Jackson's limit on the scale of a number is one that nucleus does not set. */
    @Test
    void namesAnotherLimitOfJackson() throws IOException {
        try (var parser = Parsers.json(stream("1e1000000"))) {
            parser.nextToken();
            assertRefusedJson("JSON beyond a limit of the reader", parser::getBigIntegerValue);
        }
    }

    /** The type of the stream's exception can permit a stale copy, so it must not be wrapped. */
    @Test
    void passesOnTheExceptionOfTheStream() throws IOException {
        final var failure = new IOException("broken");
        final var broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw failure;
            }
        };
        try (var parser = Parsers.json(new SequenceInputStream(stream("[\"a\","), broken))) {
            assertSame(failure, assertThrows(IOException.class, () -> {
                while (parser.nextToken() != null) {
                    parser.getText();
                }
            }));
        }
    }

    @Test
    void passesOnTheExceptionOfClosingTheStream() throws IOException {
        final var failure = new IOException("broken");
        final var parser = Parsers.json(new FilterInputStream(stream("0")) {
            @Override
            public void close() throws IOException {
                throw failure;
            }
        });
        assertSame(failure, assertThrows(IOException.class, parser::close));
    }

    /**
     * A string is only read when it is asked for, so each of these can be the call that runs into it. Twice the limit,
     * since Jackson checks a length while it reads only block by block, and some of these ask for no more.
     */
    @ParameterizedTest
    @MethodSource
    void refusesLongStringFromWhatReadsIt(final ParserCall call) throws IOException {
        try (var parser = Parsers.json(stream("\"" + "a".repeat(2 * MAX_JSON_STRING) + "\""))) {
            parser.nextToken();
            assertRefusedJson("A string longer than the " + MAX_JSON_STRING + " characters allowed",
                    () -> call.on(parser));
        }
    }

    static Stream<Named<ParserCall>> refusesLongStringFromWhatReadsIt() {
        return Stream.of(call("getText", JsonParser::getText), call("getTextCharacters", JsonParser::getTextCharacters),
                call("getTextLength", JsonParser::getTextLength), call("getTextOffset", JsonParser::getTextOffset),
                call("getText to a writer", parser -> parser.getText(Writer.nullWriter())),
                call("getValueAsString", JsonParser::getValueAsString),
                call("getValueAsString with a fallback", parser -> parser.getValueAsString("a")),
                call("getValueAsInt", JsonParser::getValueAsInt),
                call("getValueAsInt with a fallback", parser -> parser.getValueAsInt(1)),
                call("getValueAsLong", JsonParser::getValueAsLong),
                call("getValueAsLong with a fallback", parser -> parser.getValueAsLong(1)),
                call("getValueAsDouble", JsonParser::getValueAsDouble),
                call("getValueAsDouble with a fallback", parser -> parser.getValueAsDouble(1)),
                call("finishToken", JsonParser::finishToken));
    }

    @ParameterizedTest
    @MethodSource
    void refusesTheValueOfAnotherType(final ParserCall call) throws IOException {
        try (var parser = Parsers.json(stream("[]"))) {
            parser.nextToken();
            assertRefusedJson(JSON_NOT_WELL_FORMED, () -> call.on(parser));
        }
    }

    static Stream<Named<ParserCall>> refusesTheValueOfAnotherType() {
        return Stream.of(call("getBigIntegerValue", JsonParser::getBigIntegerValue),
                call("getBooleanValue", JsonParser::getBooleanValue), call("getByteValue", JsonParser::getByteValue),
                call("getShortValue", JsonParser::getShortValue), call("getDecimalValue", JsonParser::getDecimalValue),
                call("getDoubleValue", JsonParser::getDoubleValue), call("getFloatValue", JsonParser::getFloatValue),
                call("getIntValue", JsonParser::getIntValue), call("getLongValue", JsonParser::getLongValue),
                call("getNumberType", JsonParser::getNumberType), call("getNumberValue", JsonParser::getNumberValue),
                call("getNumberValueExact", JsonParser::getNumberValueExact),
                call("getNumberValueDeferred", JsonParser::getNumberValueDeferred),
                call("getBinaryValue", JsonParser::getBinaryValue),
                call("readBinaryValue", parser -> parser.readBinaryValue(OutputStream.nullOutputStream())));
    }

    @ParameterizedTest
    @MethodSource
    void refusesFromTheMethodThatSkips(final ParserCall call) throws IOException {
        try (var parser = Parsers.json(stream("[secret]"))) {
            parser.nextToken();
            assertRefusedJson(JSON_NOT_WELL_FORMED, () -> call.on(parser));
        }
    }

    static Stream<Named<ParserCall>> refusesFromTheMethodThatSkips() {
        return Stream.of(call("nextToken", JsonParser::nextToken), call("nextValue", JsonParser::nextValue),
                call("skipChildren", JsonParser::skipChildren), call("nextFieldName", JsonParser::nextFieldName));
    }

    /** No document makes these fail, so the parser below is made to. */
    @Test
    void refusesWhatTheCurrentNameRunsInto() {
        final var parser = new RefusingParser(new JsonParserDelegate(null) {
            @Override
            public String currentName() throws IOException {
                throw new JsonParseException("secret");
            }
        });
        assertRefusedJson(JSON_NOT_WELL_FORMED, parser::currentName);
    }

    @Test
    @SuppressWarnings("deprecation") // getCurrentName is overridden too, so it is called too
    void passesOnWhatTheParserGives() throws IOException {
        try (var parser = Parsers.json(stream("{\"a\":1}"))) {
            parser.nextToken();
            parser.nextToken();
            assertEquals("a", parser.currentName());
            assertEquals("a", parser.getCurrentName());
            assertEquals(JsonToken.VALUE_NUMBER_INT, parser.nextValue());
            assertFalse(parser.isNaN());
            assertEquals(JsonParser.NumberTypeFP.UNKNOWN, parser.getNumberTypeFP());
            assertNull(parser.getEmbeddedObject());
            assertNull(parser.getObjectId());
            assertNull(parser.getTypeId());
            assertTrue(parser.getValueAsBoolean());
            assertTrue(parser.getValueAsBoolean(false));
        }
    }

    @Test
    void passesOnTheValuesOfNumber() throws IOException {
        try (var parser = Parsers.json(stream("1"))) {
            parser.nextToken();
            assertEquals(BigInteger.ONE, parser.getBigIntegerValue());
            assertEquals((byte) 1, parser.getByteValue());
            assertEquals((short) 1, parser.getShortValue());
            assertEquals(BigDecimal.ONE, parser.getDecimalValue());
            assertEquals(1.0, parser.getDoubleValue());
            assertEquals(1.0f, parser.getFloatValue());
            assertEquals(1, parser.getIntValue());
            assertEquals(1L, parser.getLongValue());
            assertEquals(JsonParser.NumberType.INT, parser.getNumberType());
            assertEquals(1, parser.getNumberValue());
            assertEquals(1, parser.getNumberValueExact());
            assertEquals(1, parser.getNumberValueDeferred());
            assertEquals(1, parser.getValueAsInt());
            assertEquals(1, parser.getValueAsInt(2));
            assertEquals(1L, parser.getValueAsLong());
            assertEquals(1L, parser.getValueAsLong(2));
            assertEquals(1.0, parser.getValueAsDouble());
            assertEquals(1.0, parser.getValueAsDouble(2));
        }
    }

    @Test
    void passesOnTheValuesOfStringAndBoolean() throws IOException {
        try (var parser = Parsers.json(stream("[\"aGk=\",true]"))) {
            parser.nextToken();
            parser.nextToken();
            final var text = new StringWriter();
            assertEquals(4, parser.getText(text));
            assertEquals("aGk=", text.toString());
            assertEquals("aGk=", parser.getValueAsString());
            assertEquals("aGk=", parser.getValueAsString("a"));
            assertArrayEquals("hi".getBytes(UTF_8), parser.getBinaryValue());
            final var bytes = new ByteArrayOutputStream();
            assertEquals(2, parser.readBinaryValue(bytes));
            assertEquals("hi", bytes.toString(UTF_8));
            parser.finishToken();
            parser.nextToken();
            assertTrue(parser.getBooleanValue());
        }
    }

    /** A method that a later Jackson adds would pass its exceptions on as they are. */
    @Test
    void overridesEveryMethodThatCanThrow() {
        final var missing = Stream.of(JsonParserDelegate.class.getDeclaredMethods())
                .filter(method -> List.of(method.getExceptionTypes()).contains(IOException.class))
                .filter(method -> !declares(RefusingParser.class, method)).map(Method::toString).toList();
        assertEquals(List.of(), missing);
    }

    @Test
    void jsonDocumentLimit() {
        assertDoesNotThrow(() -> readJson(padded("[", " ", MAX_JSON_BYTES, "]")));
        assertRefusedJson("A document larger than the " + MAX_JSON_BYTES + " bytes allowed",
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
        reader.nextTag();
        reader.close();
        assertEquals(0, content.closed);
    }

    @Test
    void xmlGivesTheResultOfTheReading() throws RefusedDocumentException {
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

    private static Arguments refusal(final String name, final String document, final String text) {
        return arguments(Named.of(name, document), text);
    }

    private static String rootText(final XMLStreamReader reader) throws XMLStreamException {
        reader.nextTag();
        return reader.getElementText();
    }

    private static <T> void assertRefused(final String text, final InputStream document,
            final Parsers.Reading<T> reading) {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> Parsers.xml(document, reading));
        assertEquals(text, refusal.getMessage());
        assertNull(refusal.getCause());
    }

    private static Arguments jsonCase(final String name, final int limit, final IntFunction<String> document,
            final String text) {
        return arguments(Named.of(name, limit), document, text);
    }

    private static Arguments jsonRefusal(final String name, final byte[] document, final String text) {
        return arguments(Named.of(name, document), text);
    }

    private static Named<ParserCall> call(final String name, final ParserCall call) {
        return Named.of(name, call);
    }

    private static boolean declares(final Class<?> type, final Method method) {
        return Stream.of(type.getDeclaredMethods()).anyMatch(own -> own.getName().equals(method.getName())
                && Arrays.equals(own.getParameterTypes(), method.getParameterTypes()));
    }

    private static void assertRefusedJson(final String text, final Executable reading) {
        final var refusal = assertThrows(RefusedDocumentException.class, reading);
        assertEquals(text, refusal.getMessage());
        assertNull(refusal.getCause());
    }

    /** One call of a method of the parser. */
    @FunctionalInterface
    interface ParserCall {

        void on(JsonParser parser) throws IOException;
    }

    private static Arguments limit(final String name, final int limit, final IntFunction<String> document) {
        return arguments(Named.of(name, limit), document);
    }

    private static String repeated(final int count, final IntFunction<String> part, final String start,
            final String end) {
        return IntStream.range(0, count).mapToObj(part).collect(Collectors.joining("", start, end));
    }

    /** An element with that many processing instructions, each with a target of its own. */
    private static String targets(final int count) {
        return repeated(count, i -> "<?a" + i + "?>", "<r>", "</r>");
    }

    private static InputStream stream(final String content) {
        return new ByteArrayInputStream(content.getBytes(UTF_8));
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
        final var reader = Parsers.xml(content);
        while (reader.hasNext()) {
            reader.next();
        }
        reader.close();
    }
}
