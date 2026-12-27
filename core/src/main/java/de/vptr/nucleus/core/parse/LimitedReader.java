package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_ITEM;
import static de.vptr.nucleus.core.parse.Parsers.MAX_XML_NAMES;

import java.util.HashSet;
import java.util.Set;

import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.stream.util.StreamReaderDelegate;

/**
 * Holds a document to two limits that the JDK's reader lacks: the size of one item, and the number of different names,
 * which are those of elements and attributes and the targets of processing instructions. The JDK keeps every name until
 * the reader is gone, so without this a document within all other limits can fill the heap with them. What it refuses
 * is an {@link XMLStreamException} around a {@link RefusedDocumentException}.
 */
final class LimitedReader extends StreamReaderDelegate {

    /** Counts what the reader takes from the document, to be restarted for each item. */
    private final BoundedStream item;
    private final Set<String> names = new HashSet<>();

    LimitedReader(final XMLStreamReader reader, final BoundedStream item) {
        super(reader);
        this.item = item;
    }

    @Override
    public int next() throws XMLStreamException {
        this.item.restart();
        final var event = super.next();
        if (event == START_ELEMENT) {
            this.names.add(this.getLocalName());
            for (var i = 0; i < this.getAttributeCount(); i++) {
                this.names.add(attributeName(this, i));
            }
        } else if (event == PROCESSING_INSTRUCTION) {
            this.names.add(this.getPITarget());
        }
        if (this.names.size() > MAX_XML_NAMES) {
            throw refused("More than the " + MAX_XML_NAMES + " different names allowed");
        }
        return event;
    }

    /** As the JDK's, but over {@link #next()}: the JDK's own would pass names by uncounted. */
    @Override
    public int nextTag() throws XMLStreamException {
        var event = this.next();
        while (event == COMMENT || event == PROCESSING_INSTRUCTION || this.isWhiteSpace()) {
            event = this.next();
        }
        if (event != START_ELEMENT && event != END_ELEMENT) {
            throw refused("Expected the start or end of an element");
        }
        return event;
    }

    /** As the JDK's, but over {@link #next()}: the JDK's own would pass names by uncounted. */
    @Override
    public String getElementText() throws XMLStreamException {
        if (!this.isStartElement()) {
            throw refused("Not at the start of an element");
        }
        final var text = new StringBuilder();
        for (var event = this.next(); event != END_ELEMENT; event = this.next()) {
            if (event == START_ELEMENT) {
                throw refused("Expected text only");
            }
            if (event != COMMENT && event != PROCESSING_INSTRUCTION) {
                this.join(text);
            }
        }
        return text.toString();
    }

    /** An attribute's name as written. The JDK splits it at the colon even without namespace handling. */
    static String attributeName(final XMLStreamReader reader, final int index) {
        final var prefix = reader.getAttributePrefix(index);
        final var name = reader.getAttributeLocalName(index);
        return prefix.isEmpty() ? name : prefix + ':' + name;
    }

    /** A refusal in the type that the methods of StAX may throw. */
    static XMLStreamException refused(final String text) {
        return new XMLStreamException(new RefusedDocumentException(text));
    }

    private void join(final StringBuilder text) throws XMLStreamException {
        if (text.append(this.getText()).length() > MAX_XML_ITEM) {
            throw refused("Text longer than the " + MAX_XML_ITEM + " characters allowed");
        }
    }
}
