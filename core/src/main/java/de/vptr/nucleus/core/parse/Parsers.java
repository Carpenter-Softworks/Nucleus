package de.vptr.nucleus.core.parse;

import java.io.IOException;
import java.io.InputStream;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;

/**
 * Streaming readers for XML and JSON from an upstream, with limits. The limits are far above the largest values
 * measured on 2026-12-25: for JSON a document of 78.7 MB, a string of 259,296 characters, nesting 7, a number of 9
 * characters and a name of 158; for XML a document of 46 MB, depth 7, 6 attributes and a name of 18.
 *
 * <p>
 * The parsers' exception messages can quote the document: do not log them or pass them on.
 */
public final class Parsers {

    static final long MAX_JSON_BYTES = 256L << 20;
    static final int MAX_JSON_STRING = 4 << 20;
    static final int MAX_JSON_DEPTH = 100;
    static final int MAX_JSON_NUMBER = 100;
    static final int MAX_JSON_NAME = 10_000;
    static final long MAX_XML_BYTES = 128L << 20;
    static final int MAX_XML_DEPTH = 100;
    static final int MAX_XML_ATTRIBUTES = 100;
    static final int MAX_XML_NAME = 1000;

    private static final JsonFactory JSON =
            JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(MAX_JSON_STRING)
                            .maxNestingDepth(MAX_JSON_DEPTH).maxNumberLength(MAX_JSON_NUMBER)
                            .maxNameLength(MAX_JSON_NAME).build())
                    .build();

    private Parsers() {
    }

    /**
     * A reader that refuses any DOCTYPE. It holds the document to {@link #MAX_XML_BYTES} bytes, {@link #MAX_XML_DEPTH}
     * nested elements, {@link #MAX_XML_ATTRIBUTES} attributes per element and {@link #MAX_XML_NAME} characters per
     * name. Namespace declarations do not count as attributes; the name limit holds for a prefix, a local name and a
     * namespace URI each. One text can arrive in several pieces, for example where it has <code>&amp;lt;</code>.
     * Closing the reader does not close the stream, so the caller does: the JDK closes it only when it has read to the
     * end.
     *
     * @throws XMLStreamException
     *             from here or from the reader, for a document that exceeds a limit or cannot be read
     */
    public static XMLStreamReader xml(final InputStream content) throws XMLStreamException {
        // The JDK's own, and one per call: factories are not specified as thread-safe.
        final var factory = XMLInputFactory.newDefaultFactory();
        // "deny" refuses every DOCTYPE. SUPPORT_DTD=false alone would only skip it.
        factory.setProperty("jdk.xml.dtd.support", "deny");
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setProperty("jdk.xml.maxElementDepth", MAX_XML_DEPTH);
        factory.setProperty("jdk.xml.elementAttributeLimit", MAX_XML_ATTRIBUTES);
        factory.setProperty("jdk.xml.maxXMLNameLimit", MAX_XML_NAME);
        // No limit: these also count built-in references such as &lt;, and at their default of 100,000 the metadata of
        // an Eclipse release is refused. Without a DOCTYPE no other entity can exist, and the document limit holds.
        factory.setProperty("jdk.xml.maxGeneralEntitySizeLimit", 0);
        factory.setProperty("jdk.xml.totalEntitySizeLimit", 0);
        return factory.createXMLStreamReader(new BoundedStream(content, MAX_XML_BYTES));
    }

    /**
     * A parser that holds the document to {@link #MAX_JSON_BYTES} bytes, {@link #MAX_JSON_DEPTH} nesting levels,
     * {@link #MAX_JSON_STRING} characters per string, {@link #MAX_JSON_NUMBER} per number and {@link #MAX_JSON_NAME}
     * per name. A string's length is only checked when the string is read. Closing the parser closes the stream.
     *
     * @throws IOException
     *             from here or from the parser, for a document that exceeds a limit or cannot be read
     */
    public static JsonParser json(final InputStream content) throws IOException {
        return JSON.createParser(new BoundedStream(content, MAX_JSON_BYTES));
    }
}
