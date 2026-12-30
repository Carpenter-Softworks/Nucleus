package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_DEPTH;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_NAME;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_NUMBER;
import static de.vptr.nucleus.core.parse.Parsers.MAX_JSON_STRING;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.CharacterCodingException;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.Base64Variant;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.core.util.JsonParserDelegate;

/**
 * Makes what Jackson's parser and the decoder throw for a document a {@link RefusedDocumentException}, whose type lets
 * a stale copy stand in. Every other {@link IOException} leaves as it is, since the type of the stream's says whether
 * one may. The conversion goes by the exception's type, whoever threw it.
 *
 * <p>
 * Every method of {@link JsonParserDelegate} that declares {@link IOException} is overridden here. The other methods of
 * {@link JsonParser} that declare it call these, except {@code releaseBuffered}, which calls nothing, and
 * {@code readValueAs…} and {@code readValuesAs…}, which go through a codec, and this parser has none.
 */
final class RefusingParser extends JsonParserDelegate {

    /**
     * The name of one of Jackson's limits, read at its own place only. The pattern is strict, since only fixed words
     * and two counts may stand before the name that is read. Jackson writes the counts with the default locale's
     * digits.
     */
    private static final Pattern LIMIT = Pattern.compile("\\A[A-Za-z ]+ \\(\\p{Nd}+\\) exceeds the maximum allowed "
            + "\\(\\p{Nd}+, from `StreamReadConstraints\\.(getMax[A-Za-z]+)\\(\\)`\\)");

    /** A call of the parser. */
    @FunctionalInterface
    private interface Call<T> {

        T run() throws IOException;
    }

    RefusingParser(final JsonParser parser) {
        super(parser);
    }

    // These run once or more for each token of a large document, so they make no lambda.

    @Override
    public JsonToken nextToken() throws IOException {
        try {
            return super.nextToken();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    @Override
    public JsonParser skipChildren() throws IOException {
        try {
            return super.skipChildren();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    @Override
    public String currentName() throws IOException {
        try {
            return super.currentName();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    @Override
    public char[] getTextCharacters() throws IOException {
        try {
            return super.getTextCharacters();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    @Override
    public int getTextLength() throws IOException {
        try {
            return super.getTextLength();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    @Override
    public int getTextOffset() throws IOException {
        try {
            return super.getTextOffset();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    @Override
    public String getText() throws IOException {
        try {
            return super.getText();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    @Override
    public int getText(final Writer writer) throws IOException {
        return refusing(() -> super.getText(writer));
    }

    @Override
    public JsonToken nextValue() throws IOException {
        return refusing(() -> super.nextValue());
    }

    // Deprecated as the method it overrides, which lets it call that one. Left out, it would not convert.
    @Deprecated
    @Override
    public String getCurrentName() throws IOException {
        return refusing(() -> super.getCurrentName());
    }

    @Override
    public boolean isNaN() throws IOException {
        return refusing(() -> super.isNaN());
    }

    @Override
    public BigInteger getBigIntegerValue() throws IOException {
        return refusing(() -> super.getBigIntegerValue());
    }

    @Override
    public boolean getBooleanValue() throws IOException {
        return refusing(() -> super.getBooleanValue());
    }

    @Override
    public byte getByteValue() throws IOException {
        return refusing(() -> super.getByteValue());
    }

    @Override
    public short getShortValue() throws IOException {
        return refusing(() -> super.getShortValue());
    }

    @Override
    public BigDecimal getDecimalValue() throws IOException {
        return refusing(() -> super.getDecimalValue());
    }

    @Override
    public double getDoubleValue() throws IOException {
        return refusing(() -> super.getDoubleValue());
    }

    @Override
    public float getFloatValue() throws IOException {
        return refusing(() -> super.getFloatValue());
    }

    @Override
    public int getIntValue() throws IOException {
        return refusing(() -> super.getIntValue());
    }

    @Override
    public long getLongValue() throws IOException {
        return refusing(() -> super.getLongValue());
    }

    @Override
    public NumberType getNumberType() throws IOException {
        return refusing(() -> super.getNumberType());
    }

    @Override
    public NumberTypeFP getNumberTypeFP() throws IOException {
        return refusing(() -> super.getNumberTypeFP());
    }

    @Override
    public Number getNumberValue() throws IOException {
        return refusing(() -> super.getNumberValue());
    }

    @Override
    public Number getNumberValueExact() throws IOException {
        return refusing(() -> super.getNumberValueExact());
    }

    @Override
    public Object getNumberValueDeferred() throws IOException {
        return refusing(() -> super.getNumberValueDeferred());
    }

    @Override
    public int getValueAsInt() throws IOException {
        return refusing(() -> super.getValueAsInt());
    }

    @Override
    public int getValueAsInt(final int fallback) throws IOException {
        return refusing(() -> super.getValueAsInt(fallback));
    }

    @Override
    public long getValueAsLong() throws IOException {
        return refusing(() -> super.getValueAsLong());
    }

    @Override
    public long getValueAsLong(final long fallback) throws IOException {
        return refusing(() -> super.getValueAsLong(fallback));
    }

    @Override
    public double getValueAsDouble() throws IOException {
        return refusing(() -> super.getValueAsDouble());
    }

    @Override
    public double getValueAsDouble(final double fallback) throws IOException {
        return refusing(() -> super.getValueAsDouble(fallback));
    }

    @Override
    public boolean getValueAsBoolean() throws IOException {
        return refusing(() -> super.getValueAsBoolean());
    }

    @Override
    public boolean getValueAsBoolean(final boolean fallback) throws IOException {
        return refusing(() -> super.getValueAsBoolean(fallback));
    }

    @Override
    public String getValueAsString() throws IOException {
        return refusing(() -> super.getValueAsString());
    }

    @Override
    public String getValueAsString(final String fallback) throws IOException {
        return refusing(() -> super.getValueAsString(fallback));
    }

    @Override
    public Object getEmbeddedObject() throws IOException {
        return refusing(() -> super.getEmbeddedObject());
    }

    @Override
    public byte[] getBinaryValue(final Base64Variant variant) throws IOException {
        return refusing(() -> super.getBinaryValue(variant));
    }

    @Override
    public int readBinaryValue(final Base64Variant variant, final OutputStream out) throws IOException {
        return refusing(() -> super.readBinaryValue(variant, out));
    }

    @Override
    public Object getObjectId() throws IOException {
        return refusing(() -> super.getObjectId());
    }

    @Override
    public Object getTypeId() throws IOException {
        return refusing(() -> super.getTypeId());
    }

    // These return nothing, which refusing() cannot.

    @Override
    public void close() throws IOException {
        try {
            super.close();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    @Override
    public void finishToken() throws IOException {
        try {
            super.finishToken();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    private static <T> T refusing(final Call<T> call) throws IOException {
        try {
            return call.run();
        } catch (final IOException e) {
            throw refusal(e);
        }
    }

    /** The refusal that a failure stands for, or the failure itself. Nothing of its message is taken over. */
    private static IOException refusal(final IOException failure) {
        return switch (failure) {
            case final StreamConstraintsException e -> new RefusedDocumentException(limit(e));
            case final JacksonException _ -> new RefusedDocumentException("JSON that is not well-formed");
            case final CharacterCodingException _ -> new RefusedDocumentException("JSON that is not valid UTF-8");
            default -> failure;
        };
    }

    private static String limit(final StreamConstraintsException failure) {
        final var name = LIMIT.matcher(String.valueOf(failure.getOriginalMessage()));
        return switch (name.find() ? name.group(1) : "") {
            case "getMaxNestingDepth" -> "Objects and arrays nested deeper than the " + MAX_JSON_DEPTH + " allowed";
            case "getMaxStringLength" -> "A string longer than the " + MAX_JSON_STRING + " characters allowed";
            case "getMaxNumberLength" -> "A number longer than the " + MAX_JSON_NUMBER + " digits allowed";
            case "getMaxNameLength" -> "A name longer than the " + MAX_JSON_NAME + " characters allowed";
            default -> "JSON beyond a limit of the reader";
        };
    }
}
