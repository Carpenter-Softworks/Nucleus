package de.vptr.nucleus.core.npm;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.parse.Parsers;

/**
 * A package document whose tarball links are replaced while it is read: every {@code versions.<version>.dist.tarball},
 * each time it appears, since a client takes the last of two equal names. All else keeps its names, strings and number
 * texts. The upstream's document is parsed only as far as this stream is read, and not held.
 *
 * <p>
 * The document is one JSON object. That it was, and that nothing followed it, is known only at the end of this stream:
 * use nothing from it before. Exceptions of the upstream's stream leave as they are, and a document that the parser
 * refuses ends in a {@code RefusedDocumentException}. No byte beyond the given limit leaves this stream, which fails
 * instead.
 */
final class RewrittenMetadata extends InputStream {

    /** The link that replaces the one of a version. */
    @FunctionalInterface
    interface Links {

        /** Throws for a version key that cannot be served. */
        String of(String version) throws IOException;
    }

    private final JsonParser parser;
    private final ByteArrayOutputStream written = new ByteArrayOutputStream();
    private final JsonGenerator generator;
    private final long maxBytes;
    private final Links links;
    /** How much was written so far. */
    private long size;
    /** What was written and not yet read. */
    private InputStream ready = InputStream.nullInputStream();
    private boolean ended;

    RewrittenMetadata(final InputStream document, final long maxBytes, final Links links) throws IOException {
        this.parser = Parsers.json(document);
        this.generator = Parsers.jsonWriter(this.written);
        this.maxBytes = maxBytes;
        this.links = links;
    }

    /** Refuses a document whose first token does not begin an object. */
    static void requireObject(final JsonToken first) throws IOException {
        if (first != JsonToken.START_OBJECT) {
            throw new IOException("The document is not a JSON object");
        }
    }

    /** Refuses anything but white space after the root, which the parser would pass on as further tokens. */
    static void requireEnd(final JsonParser parser) throws IOException {
        if (parser.nextToken() != null) {
            throw new IOException("More follows the document");
        }
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        var read = this.ready.read(buffer, offset, length);
        while (read < 0 && !this.ended) {
            this.copy();
            // The generator passes its output on in blocks, so most tokens add nothing here.
            if (this.written.size() > 0) {
                this.size += this.written.size();
                this.ready = new ByteArrayInputStream(this.written.toByteArray());
                this.written.reset();
                read = this.ready.read(buffer, offset, length);
            }
        }
        // Here and not where the size grows, so that every later read fails too.
        if (this.size > this.maxBytes) {
            throw new IOException("The rewritten document is larger than allowed");
        }
        return read;
    }

    @Override
    public int read() throws IOException {
        final var one = new byte[1];
        return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    /** Closes the upstream's stream too, without reading the rest. */
    @Override
    public void close() throws IOException {
        this.parser.close();
    }

    /** Copies the next token, and after the name of a link its replacement instead of its value. */
    private void copy() throws IOException {
        final var first = !this.parser.hasCurrentToken();
        final var token = this.parser.nextToken();
        if (first) {
            requireObject(token);
        }
        if (token.isNumeric()) {
            // By its text: as a value, 1E400 or -0 would come out changed.
            this.generator.writeNumber(this.parser.getText());
        } else {
            this.generator.copyCurrentEvent(this.parser);
        }
        final var context = this.parser.getParsingContext();
        if (token == JsonToken.FIELD_NAME && isLink(context)) {
            this.parser.nextToken();
            this.parser.skipChildren();
            this.generator.writeString(this.links.of(context.getParent().getParent().getCurrentName()));
        } else if (context.inRoot()) {
            requireEnd(this.parser);
            this.generator.close();
            this.ended = true;
        }
    }

    /** Whether the name just read is {@code tarball} in {@code versions.<version>.dist}. */
    private static boolean isLink(final JsonStreamContext dist) {
        // The root object is at depth 1, so this one has three objects or arrays around it.
        if (dist.getNestingDepth() != 4 || !"tarball".equals(dist.getCurrentName())) {
            return false;
        }
        final var version = dist.getParent();
        final var versions = version.getParent();
        // Only the value of a name has a current name around it; an array of versions has none.
        return "dist".equals(version.getCurrentName()) && versions.inObject()
                && "versions".equals(versions.getParent().getCurrentName());
    }
}
