package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_BYTES;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_ITEM;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * An XML document that is written anew, with edits to its elements, while it is read: the upstream's document is parsed
 * only as far as this stream is read, and not held. It is read with the reader of {@link Parsers#xml} and its limits.
 *
 * <p>
 * A parser of the result reports the same elements, attributes, text and processing instructions as one of the
 * document, except for the edits. The result is UTF-8, whatever the document was. Comments and white space outside the
 * root are dropped, a CDATA section becomes text, and references and quotes are spelled anew.
 *
 * <p>
 * That the document was accepted, and that nothing followed it, is known only at the end of this stream: use nothing
 * from it before. A refusal is a {@link RefusedDocumentException}; what the document's stream or the edits throw leaves
 * as it is. After an exception, every further read fails.
 *
 * <p>
 * What is stored has to stay readable by this package, and escaping can make the result larger than the document. So no
 * more than {@link Parsers#MAX_XML_BYTES} bytes leave this stream, and one tag, processing instruction or CDATA section
 * may be written with about half of {@link Parsers#MAX_XML_ITEM} bytes at most.
 */
public final class RewrittenXml extends SteppedStream {

    /** What becomes of the document's elements. */
    @FunctionalInterface
    public interface Edits {

        /**
         * Called at the start of every element that is not inside a left-out one. An exception that it throws must
         * quote neither the name nor an attribute in its message, since the message is logged.
         *
         * @param name
         *            the element's name, as written
         * @param depth
         *            1 for the root, 2 for its children, and so on
         * @param attributes
         *            the element's, in their order, namespace declarations included; unmodifiable
         * @return the attributes to write, in their order; their names are written unchecked and their values are
         *         escaped, and both may hold only what XML and the limits of {@link Parsers#xml} allow. Empty leaves
         *         out the element and all in it, which must not be done to the root, since the result would be no XML
         *         document
         */
        Optional<Map<String, String>> edit(String name, int depth, Map<String, String> attributes) throws IOException;
    }

    private final SourceStream source;
    private final Edits edits;
    private final ByteArrayOutputStream written = new ByteArrayOutputStream();
    private final Writer writer = new OutputStreamWriter(this.written, UTF_8);
    /** How many elements are open. */
    private int depth;
    /** Empty until the first read. */
    private Optional<XMLStreamReader> reader = Optional.empty();
    /** How much was written so far. */
    private long size;
    /** Set while a start tag lacks its end, since it is not known yet whether the element has content. */
    private boolean open;
    private boolean ended;

    /** Writes the given document with the edits. {@link #close()} closes its stream. */
    public RewrittenXml(final InputStream document, final Edits edits) {
        this.source = new SourceStream(document);
        this.edits = edits;
    }

    @Override
    Optional<InputStream> step() throws IOException {
        if (this.ended) {
            return Optional.empty();
        }
        try {
            this.copy();
        } catch (final XMLStreamException e) {
            throw this.source.behind(e);
        }
        // Half, since the reader's limit on an item is not exact to the byte. It would read a long text in pieces, but
        // one limit for all items is simpler than an exception for a CDATA section.
        if (this.written.size() > MAX_XML_ITEM / 2) {
            throw new RefusedDocumentException(
                    "One item of a rewritten document larger than the " + MAX_XML_ITEM / 2 + " bytes allowed");
        }
        // The writer passes its output on in blocks, so most events add nothing here.
        this.size += this.written.size();
        if (this.size > MAX_XML_BYTES) {
            throw new RefusedDocumentException(
                    "A rewritten document larger than the " + MAX_XML_BYTES + " bytes allowed");
        }
        return taken(this.written);
    }

    /** Closes the document's stream too, without reading the rest. */
    @Override
    public void close() throws IOException {
        super.close();
        this.source.close();
    }

    /** Takes the next event of the document and writes what it stands for. */
    private void copy() throws IOException, XMLStreamException {
        final var xml = this.reader();
        switch (xml.next()) {
            case XMLStreamConstants.START_ELEMENT -> this.start(xml);
            case XMLStreamConstants.END_ELEMENT -> this.end(xml.getLocalName());
            case XMLStreamConstants.CHARACTERS -> this.text(xml.getText());
            case XMLStreamConstants.PROCESSING_INSTRUCTION -> this.instruction(xml.getPITarget(), xml.getPIData());
            case XMLStreamConstants.END_DOCUMENT -> {
                this.source.intact();
                this.writer.close();
                this.ended = true;
            }
            default -> {
                // A comment, which is dropped. The reader reports no white space outside the root.
            }
        }
    }

    private XMLStreamReader reader() throws IOException, XMLStreamException {
        if (this.reader.isEmpty()) {
            this.writer.write("<?xml version='1.0' encoding='UTF-8'?>\n");
            this.reader = Optional.of(Parsers.xml(this.source));
        }
        return this.reader.get();
    }

    private void start(final XMLStreamReader xml) throws IOException, XMLStreamException {
        // Without namespace handling, an element's local name is its name as written.
        final var name = xml.getLocalName();
        final var attributes = new LinkedHashMap<String, String>();
        for (var i = 0; i < xml.getAttributeCount(); i++) {
            attributes.put(LimitedReader.attributeName(xml, i), xml.getAttributeValue(i));
        }
        final var edited = this.edits.edit(name, this.depth + 1, Collections.unmodifiableMap(attributes));
        if (edited.isEmpty()) {
            skip(xml);
            return;
        }
        this.depth++;
        this.endStartTag();
        this.writer.append('<').append(name);
        for (final var attribute : edited.get().entrySet()) {
            this.writer.append(' ').append(attribute.getKey()).append("=\"").append(quoted(attribute.getValue()))
                    .append('"');
        }
        this.open = true;
    }

    /** Reads to the end of the element that just started. */
    private static void skip(final XMLStreamReader xml) throws XMLStreamException {
        var depth = 1;
        while (depth > 0) {
            final var event = xml.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                depth--;
            }
        }
    }

    private void end(final String name) throws IOException {
        if (this.open) {
            this.writer.write("/>");
            this.open = false;
        } else {
            this.writer.append("</").append(name).append('>');
        }
        this.depth--;
    }

    private void text(final String text) throws IOException {
        // An empty CDATA section is no content.
        if (!text.isEmpty()) {
            this.endStartTag();
            this.writer.write(escaped(text));
        }
    }

    private void instruction(final String target, final String data) throws IOException {
        this.endStartTag();
        this.writer.append("<?").append(target).append(data.isEmpty() ? "" : " ").append(data).append("?>")
                .append(this.depth == 0 ? "\n" : "");
    }

    private void endStartTag() throws IOException {
        if (this.open) {
            this.writer.write('>');
            this.open = false;
        }
    }

    /** A carriage return as such would be read as a line feed. */
    private static String escaped(final String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\r", "&#13;");
    }

    /** In an attribute value, a tab or a line feed as such would be read as a space. */
    private static String quoted(final String value) {
        return escaped(value).replace("\"", "&quot;").replace("\t", "&#9;").replace("\n", "&#10;");
    }
}
