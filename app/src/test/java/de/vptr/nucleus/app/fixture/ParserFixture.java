package de.vptr.nucleus.app.fixture;

import static io.vertx.core.parsetools.JsonParser.newParser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.jar.JarInputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.InflaterOutputStream;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.transform.TransformerFactory;
import javax.xml.validation.SchemaFactory;
import javax.xml.xpath.XPathFactory;

import jakarta.json.Json;

import org.apache.hc.client5.http.entity.compress.ContentCodecRegistry;
import org.apache.hc.client5.http.entity.compress.ContentCoding;
import org.tukaani.xz.XZInputStream;
import org.xml.sax.InputSource;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.vertx.core.json.JsonObject;

/** Deliberate ways around the readers with limits, never scanned as production code and never run. */
public final class ParserFixture {

    private ParserFixture() {
    }

    public static Object documentBuilder() {
        return DocumentBuilderFactory.newDefaultInstance();
    }

    public static Object transformer() {
        return TransformerFactory.newDefaultInstance();
    }

    public static Object schema() {
        return SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
    }

    public static Object xpath() {
        return XPathFactory.newDefaultInstance();
    }

    public static Object saxInput(final InputStream content) {
        return new InputSource(content);
    }

    public static Object xmlInput() {
        return XMLInputFactory.newDefaultFactory();
    }

    public static Object jar(final InputStream content) throws IOException {
        return new JarInputStream(content);
    }

    public static Object zipFile(final File file) throws IOException {
        return new ZipFile(file);
    }

    public static Object zipStream(final InputStream content) {
        return new ZipInputStream(content);
    }

    public static Object gzipStream(final InputStream content) throws IOException {
        return new GZIPInputStream(content);
    }

    public static Object inflater() {
        return new Inflater();
    }

    public static Object inflaterInput(final InputStream content) {
        return new InflaterInputStream(content);
    }

    public static Object inflaterOutput(final OutputStream target) {
        return new InflaterOutputStream(target);
    }

    public static Object xzStream(final InputStream content) throws IOException {
        return new XZInputStream(content);
    }

    public static Object unpackedEntity() {
        return ContentCodecRegistry.decoder(ContentCoding.GZIP);
    }

    public static Object jsonFactory() {
        return new JsonFactory();
    }

    public static Object objectMapper() {
        return new ObjectMapper();
    }

    public static Object jakartaJson(final InputStream content) {
        return Json.createReader(content);
    }

    public static Object vertxJson(final String content) {
        return new JsonObject(content);
    }

    public static Object vertxParser() {
        return newParser();
    }

    /** No violation: a reader that was made with limits can be used anywhere. */
    public static int xmlEvent(final XMLStreamReader reader) throws XMLStreamException {
        return reader.next();
    }

    /** No violation either. */
    public static JsonToken jsonToken(final JsonParser parser) throws IOException {
        return parser.nextToken();
    }
}
