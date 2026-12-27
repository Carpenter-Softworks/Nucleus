package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_BYTES;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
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
 * from it before. No more than {@link Parsers#MAX_XML_BYTES} bytes leave it. A refusal is a
 * {@link RefusedDocumentException}; what the document's stream or the edits throw leaves as it is. After an exception,
 * every further read fails.
 */
public final class RewrittenXml extends InputStream {

    /** What becomes of the document's elements. */
    @FunctionalInterface
    public interface Edits {

        /**
         * Called at the start of every element that is not inside a left-out one.
         *
         * @param path
         *            the element names from the root, as written, joined by slashes, such as
         *            {@code repository/children/child}
         * @param attributes
         *            the element's, in their order, namespace declarations included; unmodifiable
         * @return the attributes to write, in their order, which are written as they are and have to be XML names and
         *         characters; empty leaves out the element and all in it
         */
        Optional<Map<String, String>> edit(String path, Map<String, String> attributes) throws IOException;
    }

    @FunctionalInterface
    private interface Step {

        void run() throws IOException, XMLStreamException;
    }

    private final SourceStream source;
    private final Edits edits;
    private final ByteArrayOutputStream written = new ByteArrayOutputStream();
    private final Writer writer = new OutputStreamWriter(this.written, UTF_8);
    /** The names from the root to the current element; empty outside the root. */
    private String path = "";
    /** Empty until the first read. */
    private Optional<XMLStreamReader> reader = Optional.empty();
    /** How much was written so far. */
    private long size;
    /** What was written and not yet read. */
    private InputStream ready = InputStream.nullInputStream();
    /** Set while a start tag lacks its end, since it is not known yet whether the element has content. */
    private boolean open;
    private boolean ended;
    /** Set while anything is read, and left set by a failure and by {@link #close()}. */
    private boolean broken;

    /** Writes the given document with the edits. {@link #close()} closes its stream. */
    public RewrittenXml(final InputStream document, final Edits edits) {
        this.source = new SourceStream(document);
        this.edits = edits;
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        if (this.broken) {
            throw new IOException("The document was refused or closed before");
        }
        this.broken = true;
        var read = this.ready.read(buffer, offset, length);
        while (read < 0 && !this.ended) {
            this.parsing(this::copy);
            // The writer passes its output on in blocks, so most events add nothing here.
            if (this.written.size() > 0) {
                this.size += this.written.size();
                if (this.size > MAX_XML_BYTES) {
                    throw new RefusedDocumentException(
                            "A rewritten document larger than the " + MAX_XML_BYTES + " bytes allowed");
                }
                this.ready = new ByteArrayInputStream(this.written.toByteArray());
                this.written.reset();
                read = this.ready.read(buffer, offset, length);
            }
        }
        this.broken = false;
        return read;
    }

    @Override
    public int read() throws IOException {
        final var one = new byte[1];
        return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    /** Closes the document's stream too, without reading the rest. */
    @Override
    public void close() throws IOException {
        this.broken = true;
        try (this.source) {
            if (this.reader.isPresent()) {
                this.parsing(this.reader.get()::close);
            }
        }
    }

    /** Runs a step of the reader, whose exception stands for one of the stream or for a refusal. */
    private void parsing(final Step step) throws IOException {
        try {
            step.run();
        } catch (final XMLStreamException e) {
            throw this.source.behind(e);
        }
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
            // The JDK splits an attribute's name at the colon even so.
            final var prefix = xml.getAttributePrefix(i);
            final var local = xml.getAttributeLocalName(i);
            attributes.put(prefix.isEmpty() ? local : prefix + ':' + local, xml.getAttributeValue(i));
        }
        final var outer = this.path;
        this.path = outer.isEmpty() ? name : outer + '/' + name;
        final var edited = this.edits.edit(this.path, Collections.unmodifiableMap(attributes));
        if (edited.isEmpty()) {
            this.path = outer;
            skip(xml);
            return;
        }
        this.closeTag();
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
        this.path = this.path.substring(0, Math.max(this.path.lastIndexOf('/'), 0));
    }

    private void text(final String text) throws IOException {
        // An empty CDATA section is no content.
        if (!text.isEmpty()) {
            this.closeTag();
            this.writer.write(escaped(text));
        }
    }

    private void instruction(final String target, final String data) throws IOException {
        this.closeTag();
        this.writer.append("<?").append(target).append(data.isEmpty() ? "" : " ").append(data).append("?>")
                .append(this.path.isEmpty() ? "\n" : "");
    }

    private void closeTag() throws IOException {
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
