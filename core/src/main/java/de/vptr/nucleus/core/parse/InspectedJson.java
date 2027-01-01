package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.Queue;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonParser;

/**
 * Content that is passed on byte for byte and, if it begins like a JSON object, shown to an {@link Inspection} while it
 * is read. Such content is refused if the inspection refuses it, or if the parser does before the end of the root
 * value, or if a value, or the white space before one, has more than about {@link #MAX_WAITING} bytes, since it is held
 * until the parser is past it. No token after the root value is looked at: a client refuses a document with a second
 * value. Content whose first {@link #BLOCK} bytes rule out an object is not parsed at all.
 *
 * <p>
 * A block is given out only once the parser is past it, so never one with what the content is refused for: a client can
 * keep what it got of content that breaks off. Exceptions of the content's stream and of the inspection leave as they
 * are, those of the parser are {@link RefusedDocumentException}s, and after any of them every read fails.
 */
public final class InspectedJson extends SteppedStream {

    /** What is looked for in the document. */
    @FunctionalInterface
    public interface Inspection {

        /**
         * Called with the parser at each token of the document. It may read the value of the name that the parser is
         * at, and not past it. It refuses the content by throwing.
         */
        void look(JsonParser parser) throws IOException;
    }

    /** How much of the content is read to tell whether it is read as JSON, and then at a time. */
    static final int BLOCK = 8 * 1024;
    /**
     * How much may wait for the parser: about three times the largest JSON blob of 21 public images, which had 4.9 MB
     * on 2027-01-01. The longest string in one had 227,268 bytes.
     */
    static final int MAX_WAITING = 16 << 20;

    /**
     * How a JSON object begins, after the white space that JSON has. A head that ends before this is decided counts
     * too, since the object may only begin after it. Decided on the bytes: the parser decodes a whole block at once, so
     * it can fail before its first token on content that a client reads as an object.
     */
    private static final Pattern OBJECT_START = Pattern.compile("[ \\t\\r\\n]*+(?:\\{[ \\t\\r\\n]*+(?:[\"}]|\\z)|\\z)");

    private final InputStream content;
    private final Inspection inspection;
    /** The blocks that were taken from the content and not given out yet. */
    private final Queue<byte[]> waiting = new ArrayDeque<>();
    /** Present while the content is parsed. */
    private Optional<JsonParser> parser = Optional.empty();
    private boolean started;
    /** Set once what nobody looks at was handed on as the last part. */
    private boolean passed;

    /** Reads nothing yet. {@link #close()} closes the content. */
    public InspectedJson(final InputStream content, final Inspection inspection) {
        this.content = content;
        this.inspection = inspection;
    }

    @Override
    Optional<InputStream> step() throws IOException {
        if (!this.started) {
            this.start();
        }
        // The parser asks for a block only once it has used up the one before.
        while (this.parser.isPresent() && this.waiting.size() < 2) {
            this.look(this.parser.get());
        }
        if (!this.waiting.isEmpty()) {
            return Optional.of(new ByteArrayInputStream(this.waiting.remove()));
        }
        if (this.passed) {
            return Optional.empty();
        }
        this.passed = true;
        return Optional.of(this.content);
    }

    /** Closes the content too, without reading the rest. */
    @Override
    public void close() throws IOException {
        super.close();
        this.content.close();
    }

    private void start() throws IOException {
        this.started = true;
        final var head = this.content.readNBytes(BLOCK);
        this.waiting.add(head);
        if (OBJECT_START.matcher(new String(head, ISO_8859_1)).lookingAt()) {
            this.parser =
                    Optional.of(Parsers.json(new SequenceInputStream(new ByteArrayInputStream(head), new Taken())));
        }
    }

    /** Shows the next token to the inspection, and drops the parser once the document has ended. */
    private void look(final JsonParser json) throws IOException {
        // No token at all is content of white space alone.
        if (json.nextToken() != null) {
            this.inspection.look(json);
            if (!json.getParsingContext().inRoot()) {
                return;
            }
        }
        this.parser = Optional.empty();
    }

    /** What the parser reads after the head: the content block by block, each of them kept to be given out. */
    private final class Taken extends SteppedStream {

        @Override
        Optional<InputStream> step() throws IOException {
            // One block more, since a value can begin inside one.
            if (InspectedJson.this.waiting.size() > MAX_WAITING / BLOCK) {
                throw new RefusedDocumentException(
                        "JSON with a value or white space longer than the " + MAX_WAITING + " bytes allowed");
            }
            final var block = InspectedJson.this.content.readNBytes(BLOCK);
            if (block.length == 0) {
                return Optional.empty();
            }
            InspectedJson.this.waiting.add(block);
            return Optional.of(new ByteArrayInputStream(block));
        }
    }
}
