package de.vptr.nucleus.core.parse;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.RefusedContentException;

/**
 * Reads a document that is one JSON object. Of two equal names in an object the parser passes on both: a reading lets
 * the later one replace the earlier entirely, also with another type, as {@code JSON.parse} does it.
 */
public final class JsonObjects {

    /** What a caller of {@link #read} does with the object. */
    @FunctionalInterface
    public interface Reading<T> {

        /** Reads the value that the parser is at. */
        T read(JsonParser parser) throws IOException;
    }

    private JsonObjects() {
    }

    /**
     * Runs the reading on the document, with the parser at the start of the object; the reading reads up to and
     * including its end, as with {@link #nextName} until that returns null. Returns the result only once the object's
     * end was reached without an exception and nothing followed it. Closes the document. Exceptions of the stream and
     * of the parser leave as they are.
     */
    public static <T> T read(final InputStream document, final Reading<T> reading) throws IOException {
        try (var parser = Parsers.json(document)) {
            requireObject(parser.nextToken());
            final var result = reading.read(parser);
            requireEnd(parser);
            return result;
        }
    }

    /**
     * The name of the next member of the object that the parser is in, with the parser then at its value; null at the
     * object's end. A value that is an object or an array is read or skipped before the next call.
     */
    public static String nextName(final JsonParser parser) throws IOException {
        final var name = parser.nextFieldName();
        if (name != null) {
            parser.nextToken();
        }
        return name;
    }

    /** The value that the parser is at, if it is a string. */
    public static Optional<String> string(final JsonParser parser) throws IOException {
        return parser.currentToken() == JsonToken.VALUE_STRING ? Optional.of(parser.getText()) : Optional.empty();
    }

    /** Refuses a document whose first token does not begin an object. */
    static void requireObject(final JsonToken first) throws IOException {
        if (first != JsonToken.START_OBJECT) {
            throw new RefusedContentException("The document is not a JSON object");
        }
    }

    /** Refuses anything but white space after the root, which the parser would pass on as further tokens. */
    static void requireEnd(final JsonParser parser) throws IOException {
        if (parser.nextToken() != null) {
            throw new RefusedContentException("More follows the document");
        }
    }
}
