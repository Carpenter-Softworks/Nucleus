package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_DEPTH;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_STRING;
import static de.vptr.nucleus.core.parse.ParsersTest.JSON_NOT_WELL_FORMED;
import static de.vptr.nucleus.core.parse.ParsersTest.STRING_TOO_LONG;
import static de.vptr.nucleus.core.parse.ParsersTest.assertRefused;
import static de.vptr.nucleus.core.parse.ParsersTest.stream;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.io.StringWriter;
import java.io.Writer;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.core.util.JsonParserDelegate;

class RefusingParserTest {

    /** The type of the stream's exception can permit a stale copy, so it must not be wrapped. */
    @Test
    void passesOnTheExceptionOfTheStream() throws IOException {
        final var failure = new IOException("broken");
        try (var parser = Parsers.json(breaking("[\"a\",", failure))) {
            assertSame(failure, assertThrows(IOException.class, () -> {
                while (parser.nextToken() != null) {
                    parser.getText();
                }
            }));
        }
    }

    @ParameterizedTest
    @MethodSource
    void passesOnTheExceptionOfTheStreamInsideToken(final String start, final ParserCall call) throws IOException {
        final var failure = new IOException("broken");
        try (var parser = Parsers.json(breaking(start, failure))) {
            parser.nextToken();
            assertSame(failure, assertThrows(IOException.class, () -> call.on(parser)));
        }
    }

    static Stream<Arguments> passesOnTheExceptionOfTheStreamInsideToken() {
        return Stream.of(arguments("\"a", call("getText", JsonParser::getText)),
                arguments("\"a", call("getTextCharacters", JsonParser::getTextCharacters)),
                arguments("[\"a", call("skipChildren", JsonParser::skipChildren)),
                arguments("[{\"a\":\"b", call("skipChildren of an object", JsonParser::skipChildren)));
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
            assertRefused(STRING_TOO_LONG, () -> call.on(parser));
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
                call("getValueAsBoolean", JsonParser::getValueAsBoolean),
                call("getValueAsBoolean with a fallback", parser -> parser.getValueAsBoolean(true)),
                call("finishToken", JsonParser::finishToken));
    }

    @ParameterizedTest
    @MethodSource
    void refusesTheValueOfAnotherType(final ParserCall call) throws IOException {
        try (var parser = Parsers.json(stream("[]"))) {
            parser.nextToken();
            assertRefused(JSON_NOT_WELL_FORMED, () -> call.on(parser));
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

    /** The token is a number, only not one that fits. */
    @Test
    void refusesNumberTooLargeForTheType() throws IOException {
        try (var parser = Parsers.json(stream("3000000000"))) {
            assertEquals(JsonToken.VALUE_NUMBER_INT, parser.nextToken());
            assertRefused(JSON_NOT_WELL_FORMED, parser::getIntValue);
        }
    }

    @ParameterizedTest
    @MethodSource
    void refusesFromWhatReadsOn(final ParserCall call) throws IOException {
        try (var parser = Parsers.json(stream("[secret]"))) {
            parser.nextToken();
            assertRefused(JSON_NOT_WELL_FORMED, () -> call.on(parser));
        }
    }

    static Stream<Named<ParserCall>> refusesFromWhatReadsOn() {
        return Stream.of(call("nextToken", JsonParser::nextToken), call("nextValue", JsonParser::nextValue),
                call("skipChildren", JsonParser::skipChildren), call("nextFieldName", JsonParser::nextFieldName));
    }

    /** No document makes these fail, so the parser below is made to. */
    @ParameterizedTest
    @MethodSource
    @SuppressWarnings("deprecation") // getCurrentName is overridden too, so it is called too
    void refusesWhatNoDocumentMakesFail(final ParserCall call) {
        final var parser = new RefusingParser(new JsonParserDelegate(null) {
            @Override
            public String currentName() throws IOException {
                throw failure();
            }

            @Override
            @Deprecated
            public String getCurrentName() throws IOException {
                throw failure();
            }

            @Override
            public boolean isNaN() throws IOException {
                throw failure();
            }

            @Override
            public NumberTypeFP getNumberTypeFP() throws IOException {
                throw failure();
            }

            @Override
            public Object getEmbeddedObject() throws IOException {
                throw failure();
            }

            @Override
            public Object getObjectId() throws IOException {
                throw failure();
            }

            @Override
            public Object getTypeId() throws IOException {
                throw failure();
            }

            @Override
            public void close() throws IOException {
                throw failure();
            }

            private JsonParseException failure() {
                return new JsonParseException("secret");
            }
        });
        assertRefused(JSON_NOT_WELL_FORMED, () -> call.on(parser));
    }

    @SuppressWarnings("deprecation") // as above
    static Stream<Named<ParserCall>> refusesWhatNoDocumentMakesFail() {
        return Stream.of(call("currentName", JsonParser::currentName),
                call("getCurrentName", JsonParser::getCurrentName), call("isNaN", JsonParser::isNaN),
                call("getNumberTypeFP", JsonParser::getNumberTypeFP),
                call("getEmbeddedObject", JsonParser::getEmbeddedObject), call("getObjectId", JsonParser::getObjectId),
                call("getTypeId", JsonParser::getTypeId), call("close", JsonParser::close));
    }

    /** As Jackson words it where the default locale has digits of its own, such as ar-EG. */
    @Test
    void namesTheLimitWhoseCountsHaveDigitsOfAnotherScript() {
        final var parser = new RefusingParser(new JsonParserDelegate(null) {
            @Override
            public JsonToken nextToken() throws IOException {
                throw new StreamConstraintsException("Document nesting depth (٤) exceeds the maximum allowed "
                        + "(٣, from `StreamReadConstraints.getMaxNestingDepth()`)");
            }
        });
        assertRefused("Objects and arrays nested deeper than the " + MAX_JSON_DEPTH + " allowed", parser::nextToken);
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
                .filter(method -> !Modifier.isPrivate(method.getModifiers()) && !method.isSynthetic())
                .filter(method -> Stream.of(method.getExceptionTypes()).anyMatch(IOException.class::isAssignableFrom))
                .filter(method -> !declares(RefusingParser.class, method)).map(Method::toString).toList();
        assertEquals(List.of(), missing);
    }

    private static Named<ParserCall> call(final String name, final ParserCall call) {
        return Named.of(name, call);
    }

    private static boolean declares(final Class<?> type, final Method method) {
        return Stream.of(type.getDeclaredMethods()).anyMatch(own -> own.getName().equals(method.getName())
                && Arrays.equals(own.getParameterTypes(), method.getParameterTypes()));
    }

    /** A stream that gives the start of a document and then fails. */
    private static InputStream breaking(final String start, final IOException failure) {
        return new SequenceInputStream(stream(start), new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw failure;
            }
        });
    }

    /** One call of a method of the parser. */
    @FunctionalInterface
    interface ParserCall {

        void on(JsonParser parser) throws IOException;
    }
}
