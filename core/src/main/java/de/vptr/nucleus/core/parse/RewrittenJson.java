package de.vptr.nucleus.core.parse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;

import de.vptr.nucleus.core.digest.RefusedContentException;

/**
 * A JSON document that is copied token by token while it is read, with the changes of an {@link Edit}. All that the
 * edit does not change keeps its names, strings and number texts. The upstream's document is parsed only as far as this
 * stream is read, and not held.
 *
 * <p>
 * The document is one JSON object. That it was, and that nothing followed it, is known only at the end of this stream:
 * use nothing from it before. Exceptions of the upstream's stream, of the parser and of the edit leave as they are, and
 * every later read fails too. No byte beyond the given limit leaves this stream, which fails instead.
 */
public final class RewrittenJson extends SteppedStream {

    /** What is changed in the copy. */
    @FunctionalInterface
    public interface Edit {

        /**
         * Asked before each token is copied, with the parser at that token. Returns whether it has dealt with the
         * token, which is then not copied. It may write to the generator either way, and what it writes comes before
         * the token.
         *
         * <p>
         * To leave out or replace a member, it deals with the name: it reads the value with
         * {@link JsonParser#nextToken()} and {@link JsonParser#skipChildren()}, and writes what takes the member's
         * place, if anything. It moves the parser only when it returns true, and never past the value of a name.
         */
        boolean apply(JsonParser parser, JsonGenerator generator) throws IOException;
    }

    private final JsonParser parser;
    private final ByteArrayOutputStream written = new ByteArrayOutputStream();
    private final JsonGenerator generator;
    private final long maxBytes;
    private final Edit edit;
    /** How much was written so far. */
    private long size;
    private boolean ended;

    /** Gives out at most {@code maxBytes} bytes. */
    public RewrittenJson(final InputStream document, final long maxBytes, final Edit edit) throws IOException {
        this.parser = Parsers.json(document);
        this.generator = Parsers.jsonWriter(this.written);
        this.maxBytes = maxBytes;
        this.edit = edit;
    }

    /**
     * Copies the token that the parser is at, and leaves the parser there. A number is written by its text. An edit
     * that holds back a part of the document copies it with this to a generator of its own.
     */
    public static void copy(final JsonParser parser, final JsonGenerator generator) throws IOException {
        if (parser.currentToken().isNumeric()) {
            // By its text: as a value, 1E400 or -0 would come out changed.
            generator.writeNumber(parser.getText());
        } else {
            generator.copyCurrentEvent(parser);
        }
    }

    @Override
    Optional<InputStream> step() throws IOException {
        if (this.ended) {
            return Optional.empty();
        }
        // The generator passes its output on in blocks, so most tokens add nothing here. An empty part for each of them
        // would double the time that a large document takes. The last token always adds something, the closing brace.
        do {
            this.copyNext();
        } while (this.written.size() == 0);
        this.size += this.written.size();
        if (this.size > this.maxBytes) {
            throw new RefusedContentException("The rewritten document is larger than allowed");
        }
        return taken(this.written);
    }

    /** Closes the upstream's stream too, without reading the rest. */
    @Override
    public void close() throws IOException {
        super.close();
        this.parser.close();
    }

    /** Copies the next token, unless the edit deals with it. */
    private void copyNext() throws IOException {
        final var first = !this.parser.hasCurrentToken();
        final var token = this.parser.nextToken();
        if (first) {
            JsonObjects.requireObject(token);
        }
        if (!this.edit.apply(this.parser, this.generator)) {
            copy(this.parser, this.generator);
        }
        if (this.parser.getParsingContext().inRoot()) {
            JsonObjects.requireEnd(this.parser);
            this.generator.close();
            this.ended = true;
        }
    }
}
