package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;

/**
 * Streaming readers for XML and JSON from an upstream, with limits, and a writer for JSON. The limits are at least
 * about three times the largest values measured on 2026-12-25: for JSON a document of 78.7 MB, a string of 259,296
 * characters, nesting 7, a number of 9 characters and a name of 158; for XML a document of 46 MB, depth 7, 6
 * attributes, a name of 18, 46 different names and at most 16 KB read for one item.
 *
 * <p>
 * A document can be refused after content of it was already handed out: use nothing from it until its end was reached
 * without an exception. {@link #xml(byte[], Reading)} and {@link #xml(InputStream, Reading)} see to that themselves.
 *
 * <p>
 * A document that is refused ends in a {@link RefusedDocumentException}, from both and from the parser of {@link #json}
 * alike. The exception's text is fixed and may be logged. The messages of the libraries' own exceptions can quote the
 * document: do not log them or pass them on. A stream that fails on its own is no refusal: its exception leaves as it
 * is.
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
    static final int MAX_XML_NAMES = 1000;
    static final int MAX_XML_ITEM = 1 << 20;

    // Without the name cache, which can keep over 100 MB of long names in this shared factory after a document.
    private static final JsonFactory JSON =
            JsonFactory.builder().disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
                    .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(MAX_JSON_STRING)
                            .maxNestingDepth(MAX_JSON_DEPTH).maxNumberLength(MAX_JSON_NUMBER)
                            .maxNameLength(MAX_JSON_NAME).build())
                    .build();

    /** The code of one of the JDK's limits, read at its own place only: a name in the document can look like one. */
    private static final Pattern JDK_CODE =
            Pattern.compile("\\AParseError at \\[row,col\\]:\\[-?\\d+,-?\\d+\\]\nMessage: (JAXP\\d{8}):");

    private Parsers() {
    }

    /**
     * What a caller of {@link #xml(byte[], Reading)} or {@link #xml(InputStream, Reading)} does with a document.
     *
     * <p>
     * It reports that a document is not what it expects through its result, not through an exception of its own. It
     * lets the reader's {@link XMLStreamException} through: its message can quote the document.
     */
    @FunctionalInterface
    public interface Reading<T> {

        /** Reads as much of the document as it needs. The result counts only once the whole document was read. */
        T read(XMLStreamReader reader) throws XMLStreamException;
    }

    /**
     * Runs the reading on the document, then reads on to its end and only then returns the reading's result.
     *
     * <p>
     * The reader refuses any DOCTYPE, and XML 1.1. It holds the document to {@link #MAX_XML_BYTES} bytes,
     * {@link #MAX_XML_DEPTH} nested elements, {@link #MAX_XML_ATTRIBUTES} attributes per element, {@link #MAX_XML_NAME}
     * characters per name (an attribute's prefix and local name each), {@link #MAX_XML_NAMES} different names and about
     * {@link #MAX_XML_ITEM} bytes per item: one tag with its attributes, one comment, CDATA section, processing
     * instruction or run of white space outside the root, and the text that {@link XMLStreamReader#getElementText()}
     * joins, counted there in characters. One text can arrive in several pieces.
     *
     * <p>
     * It does not handle namespaces: an element's name comes as written (<code>p:groupId</code>), an attribute's in
     * prefix and local name, and <code>xmlns</code> declarations are attributes. Looking up an attribute by its local
     * name ignores the prefix, so <code>x:location</code> can answer for <code>location</code>: a caller that acts on
     * one checks {@link XMLStreamReader#getAttributePrefix}.
     *
     * @throws RefusedDocumentException
     *             for a document that exceeds a limit or cannot be read
     */
    public static <T> T xml(final byte[] document, final Reading<T> reading) throws RefusedDocumentException {
        try {
            return whole(new ByteArrayInputStream(document), reading);
        } catch (final XMLStreamException e) {
            throw refusal(e);
        }
    }

    /**
     * As {@link #xml(byte[], Reading)}, from a stream, which is left to the caller to close.
     *
     * @throws RefusedDocumentException
     *             for a document that exceeds a limit or cannot be read
     * @throws IOException
     *             also the one that the stream itself threw while it was read, as it is
     */
    public static <T> T xml(final InputStream content, final Reading<T> reading) throws IOException {
        final var source = new SourceStream(content);
        try {
            final var result = whole(source, reading);
            source.intact();
            return result;
        } catch (final XMLStreamException e) {
            throw source.behind(e);
        }
    }

    /**
     * The reader itself, with its limits. Its caller has to read to the end of the document. Closing the reader does
     * not close the stream, so the caller does.
     *
     * @throws XMLStreamException
     *             from here or from the reader, for a document that exceeds a limit or cannot be read
     */
    static XMLStreamReader xml(final InputStream content) throws XMLStreamException {
        // The JDK's own, and one per call: factories are not specified as thread-safe.
        final var factory = XMLInputFactory.newDefaultFactory();
        // "deny" refuses every DOCTYPE. SUPPORT_DTD=false alone would only skip it.
        factory.setProperty("jdk.xml.dtd.support", "deny");
        // With namespaces, one tag takes as many declarations as fit into it before anything can count them.
        factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
        // A second line of defence: no external entity can be declared without a DOCTYPE, which is already refused.
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setProperty("jdk.xml.maxElementDepth", MAX_XML_DEPTH);
        factory.setProperty("jdk.xml.elementAttributeLimit", MAX_XML_ATTRIBUTES);
        factory.setProperty("jdk.xml.maxXMLNameLimit", MAX_XML_NAME);
        // No limit: these also count built-in references such as &lt;, and at their default of 100,000 the metadata of
        // an Eclipse release is refused. Without a DOCTYPE no other entity can exist, and the document limit holds.
        factory.setProperty("jdk.xml.maxGeneralEntitySizeLimit", 0);
        factory.setProperty("jdk.xml.totalEntitySizeLimit", 0);
        // The JDK's reader closes its stream at the end of the document, which is the caller's to close.
        final var kept = new FilterInputStream(content) {
            @Override
            public void close() {
                // Left open.
            }
        };
        final var item = new BoundedStream(new BoundedStream(kept, MAX_XML_BYTES, "A document"), MAX_XML_ITEM,
                "One item of a document");
        final var reader = factory.createXMLStreamReader(item);
        // The JDK reads 1.1 with other code, which ignores the limit on depth and handles namespaces regardless.
        if ("1.1".equals(reader.getVersion())) {
            throw LimitedReader.refused("XML 1.1, which is not read");
        }
        return new LimitedReader(reader, item);
    }

    private static <T> T whole(final InputStream content, final Reading<T> reading) throws XMLStreamException {
        final var reader = xml(content);
        final var result = reading.read(reader);
        while (reader.hasNext()) {
            reader.next();
        }
        return result;
    }

    /** The refusal that a failure of the reader stands for. Nothing of its message is taken over. */
    static RefusedDocumentException refusal(final XMLStreamException failure) {
        if (failure.getNestedException() instanceof final RefusedDocumentException refused) {
            return refused;
        }
        // The words of the JDK's messages are in the JVM's language, so only the code is read.
        final var code = JDK_CODE.matcher(String.valueOf(failure.getMessage()));
        return new RefusedDocumentException(code.find() ? limit(code.group(1)) : "XML that is not well-formed");
    }

    private static String limit(final String code) {
        return switch (code) {
            case "JAXP00010008" -> "A DOCTYPE, which is not read";
            case "JAXP00010006" -> "Elements nested deeper than the " + MAX_XML_DEPTH + " allowed";
            case "JAXP00010002" -> "More than the " + MAX_XML_ATTRIBUTES + " attributes allowed on one element";
            case "JAXP00010005" -> "A name longer than the " + MAX_XML_NAME + " characters allowed";
            default -> "XML beyond a limit of the reader";
        };
    }

    /**
     * A parser for UTF-8 that holds the document to {@link #MAX_JSON_BYTES} bytes, {@link #MAX_JSON_DEPTH} nesting
     * levels, {@link #MAX_JSON_STRING} characters per string, {@link #MAX_JSON_NUMBER} digits per number and
     * {@link #MAX_JSON_NAME} characters per name. A string's length is only checked when the string is read. Duplicate
     * names in an object and a second document after the first are passed on. Clients such as npm take the last of two
     * equal names, so the caller has to decide: Jackson's own check would keep every name of an object. Closing the
     * parser closes the stream.
     *
     * <p>
     * A document that exceeds a limit, is not well-formed or is not valid UTF-8 ends in a
     * {@link RefusedDocumentException} from whichever of the parser's methods runs into it. An exception of the stream
     * leaves as it is.
     *
     * <p>
     * {@link JsonParser#getIntValue()} and its siblings refuse a token of another type, and a number too large for
     * theirs, as "JSON that is not well-formed" although the document may be fine, so look at the token first. The
     * {@code getValueAs…} methods give a fallback instead. Jackson's unchecked exceptions are not converted.
     * {@code delegate()} gives the parser below, which converts nothing.
     *
     * @throws IOException
     *             from here or from the parser, for a document that is refused or a stream that fails
     */
    public static JsonParser json(final InputStream content) throws IOException {
        // Jackson, decoding itself without its name cache, would replace invalid UTF-8; this decoder refuses it. Read
        // this way, UTF-16, UTF-32 and a byte order mark are refused too; RFC 8259 allows none of them between systems.
        return new RefusingParser(JSON.createParser(
                new InputStreamReader(new BoundedStream(content, MAX_JSON_BYTES, "A document"), UTF_8.newDecoder())));
    }

    /** Refuses a document whose first token does not begin an object. */
    public static void requireObject(final JsonToken first) throws IOException {
        if (first != JsonToken.START_OBJECT) {
            throw new IOException("The document is not a JSON object");
        }
    }

    /** Refuses anything but white space after the root, which the parser would pass on as further tokens. */
    public static void requireEnd(final JsonParser parser) throws IOException {
        if (parser.nextToken() != null) {
            throw new IOException("More follows the document");
        }
    }

    /**
     * A generator for UTF-8. It writes what it is given, two equal names in an object included. A caller that copies
     * from {@link #json} writes a number with {@code writeNumber(parser.getText())}, since any other way can change its
     * text. Closing the generator closes the stream.
     */
    public static JsonGenerator jsonWriter(final OutputStream out) throws IOException {
        return JSON.createGenerator(out);
    }
}
