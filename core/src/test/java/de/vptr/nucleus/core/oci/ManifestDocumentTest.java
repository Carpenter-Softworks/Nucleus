package de.vptr.nucleus.core.oci;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

class ManifestDocumentTest {

    private static final String URLS = "A member \"urls\"";
    private static final String DATA = "A member \"data\" other than \"e30=\"";

    private static final String BLOB_URLS = "A member \"urls\" as in a manifest";
    private static final String BLOB_DATA = "A member \"data\" as in a manifest, other than \"e30=\"";

    private static final String UNDESCRIBED =
            "An embedded configuration that its type, digest and size do not describe";

    private static final String OCI_TYPE = "application/vnd.oci.image.config.v1+json";
    private static final String DOCKER_TYPE = "application/vnd.docker.container.image.v1+json";
    private static final byte[] CONFIGURATION = "{\"os\":\"linux\"}".getBytes(UTF_8);
    private static final String SHA256 = Digest.sha256Of(CONFIGURATION).toString();
    private static final String MEDIA_TYPE = "\"mediaType\":\"" + OCI_TYPE + "\"";
    private static final String DIGEST = "\"digest\":\"" + SHA256 + "\"";
    private static final String SIZE = "\"size\":" + CONFIGURATION.length;
    private static final String EMBEDDED = "\"data\":\"" + Base64.getEncoder().encodeToString(CONFIGURATION) + "\"";
    /** A {@code config} that describes what it embeds. */
    private static final String GOOD = object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED);

    private static String object(final String... members) {
        return "{" + String.join(",", members) + "}";
    }

    private static String manifest(final String config) {
        return "{\"schemaVersion\":2,\"config\":" + config + ",\"layers\":[{\"size\":1}]}";
    }

    private static Optional<Digest> check(final String document, final boolean image) throws IOException {
        return ManifestDocument.check(document.getBytes(UTF_8), image);
    }

    private static void assertRefused(final String reason, final String document, final boolean image) {
        assertEquals(reason, assertThrows(RefusedContentException.class, () -> check(document, image)).getMessage());
    }

    /** Refused the same way as an image manifest and as an index. */
    private static void assertRefused(final String reason, final String document) {
        assertRefused(reason, document, true);
        assertRefused(reason, document, false);
    }

    private static String nested(final int depth) {
        return "{\"a\":" + "[".repeat(depth - 1) + "]".repeat(depth - 1) + "}";
    }

    private static Stream<String> served() {
        return Stream.of("{}", " {\"schemaVersion\": 2, \"manifests\": [{\"platform\": {\"os\": \"linux\"}}]}\n",
                "{\"config\":{\"size\":1},\"layers\":[{\"digest\":\"sha256:00\"}]}", "{\"a\":\"urls\"}",
                "{\"a\":[\"urls\",{\"urlsx\":1,\"my-urls\":2,\"url\":3}]}",
                "{\"a\":[\"data\",{\"datas\":1,\"my-data\":2,\"dat\":3}]}",
                "{\"config\":{\"size\":2,\"data\":\"e30=\"},\"layers\":[{\"DATA\":\"e30=\"}]}", nested(100));
    }

    /** The white space of JSON and the brace of an object. */
    @Test
    void knowsTheBytesThatCanBeginManifest() {
        assertEquals(List.of(9, 10, 13, 32, 123),
                IntStream.rangeClosed(-1, 255).filter(ManifestDocument::canBeginWith).boxed().toList());
    }

    @ParameterizedTest
    @MethodSource("served")
    void acceptsOneObject(final String document) throws IOException {
        assertEquals(Optional.empty(), check(document, true));
        assertEquals(Optional.empty(), check(document, false));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "[]", "[{}]", "\"text\"", "1", "null" })
    void refusesWhatIsNoObject(final String document) {
        assertRefused("The document is not a JSON object", document);
    }

    @Test
    void refusesSecondValue() {
        assertRefused("More follows the document", "{}{}");
    }

    /** As the parser refuses it, by which the log knows a security event. */
    @ParameterizedTest
    @ValueSource(strings = { "{} x", "{}]", "{\"a\":1", "{\"data\"", "{\"data\":", "{\"data\":\"e30=\"", "{\"a\":{}",
            "{\"a\"", "<html></html>" })
    void passesRefusalOfTheParserOn(final String document) {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> check(document, true));
        assertEquals("JSON that is not well-formed", refusal.getMessage());
    }

    @Test
    void refusesDeepNesting() {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> check(nested(101), false));
        assertEquals("Objects and arrays nested deeper than the 100 allowed", refusal.getMessage());
    }

    /** As the parser decodes the name, at every depth and at every occurrence. */
    @ParameterizedTest
    @ValueSource(strings = { "{\"urls\":[]}", "{\"layers\":[{\"urls\":[\"https://example.org/layer\"]}]}",
            "{\"a\":[[{\"b\":{\"urls\":null}}]]}", "{\"annotations\":{\"urls\":\"x\"}}", "{\"URLs\":1}", "{\"Urls\":1}",
            "{\"urlſ\":1}", "{\"\\u0075rls\":1}", "{\"a\":{\"urls\":1,\"urls\":2}}",
            "{\"a\":1,\"layers\":[{},{\"urls\":[]}]}" })
    void refusesExternalUrls(final String document) {
        assertRefused(URLS, document);
    }

    /**
     * Outside a {@code config} only the empty object passes, in its one usual spelling; clients also decode an array of
     * numbers.
     */
    @ParameterizedTest
    @ValueSource(strings = { "{\"data\":\"eyJhIjoxfQ==\"}", "{\"manifests\":[{\"size\":2,\"data\":\"W10=\"}]}",
            "{\"a\":[[{\"b\":{\"data\":[123,125]}}]]}", "{\"data\":\"\"}", "{\"data\":null}", "{\"data\":1}",
            "{\"data\":{}}", "{\"data\":\"e30\"}", "{\"data\":\"E30=\"}", "{\"data\":\"e30=\\n\"}",
            "{\"annotations\":{\"data\":\"x\"}}", "{\"Data\":\"W10=\"}", "{\"\\u0064ata\":\"W10=\"}",
            "{\"data\":\"e30=\",\"data\":\"W10=\"}",
            "{\"config\":{\"data\":\"e30=\"},\"layers\":[{},{\"data\":\"W10=\"}]}" })
    void refusesEmbeddedContent(final String document) {
        assertRefused(DATA, document);
    }

    /** The empty object hides nothing that comes after it. */
    @Test
    void refusesExternalUrlsAfterEmptyObject() {
        assertRefused(URLS, "{\"config\":{\"data\":\"e30=\",\"urls\":[]}}");
    }

    private static Stream<Arguments> describing() {
        final var sha512 =
                Digest.ofBytes(DigestAlgorithm.SHA512, DigestAlgorithm.SHA512.newMessageDigest().digest(CONFIGURATION));
        final var docker = "\"mediaType\":\"" + DOCKER_TYPE + "\"";
        final var further = "\"annotations\":{\"a\":\"b\",\"size\":0},\"platform\":[1],\"sizes\":1";
        // It describes its data, which is no byte at all.
        final var nothing = object(MEDIA_TYPE, "\"digest\":\"" + Digest.sha256Of(new byte[0]) + "\"", "\"size\":0",
                "\"data\":\"\"");
        return Stream.of(Arguments.of(manifest(GOOD), SHA256),
                Arguments.of(manifest(object(docker, DIGEST, SIZE, EMBEDDED)), SHA256),
                Arguments.of(manifest(object(MEDIA_TYPE, "\"digest\":\"" + sha512 + "\"", SIZE, EMBEDDED)), SHA256),
                Arguments.of(manifest(object(further, MEDIA_TYPE, DIGEST, SIZE, EMBEDDED, "\"x\":null")), SHA256),
                Arguments.of("{\"layers\":[],\"config\":" + object(EMBEDDED, SIZE, DIGEST, MEDIA_TYPE) + "}", SHA256),
                Arguments.of(manifest(nothing), Digest.sha256Of(new byte[0]).toString()));
    }

    @ParameterizedTest
    @MethodSource("describing")
    void returnsTheDigestOfTheEmbeddedConfiguration(final String document, final String digest) throws IOException {
        assertEquals(digest, check(document, true).orElseThrow().toString());
    }

    private static Stream<String> undescribed() {
        final var otherDigest = "\"digest\":\"" + Digest.sha256Of(new byte[0]) + "\"";
        final var configs = Stream.of(
                // The media type.
                object("\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\"", DIGEST, SIZE, EMBEDDED),
                object("\"mediaType\":\"" + OCI_TYPE.toUpperCase(Locale.ROOT) + "\"", DIGEST, SIZE, EMBEDDED),
                object("\"mediaType\":\"" + OCI_TYPE + "; charset=utf-8\"", DIGEST, SIZE, EMBEDDED),
                object(DIGEST, SIZE, EMBEDDED), object("\"mediaType\":[\"" + OCI_TYPE + "\"]", DIGEST, SIZE, EMBEDDED),
                object(MEDIA_TYPE, MEDIA_TYPE, DIGEST, SIZE, EMBEDDED),
                object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED, "\"mediatype\":\"x\""),
                object("\"MediaType\":\"" + OCI_TYPE + "\"", DIGEST, SIZE, EMBEDDED),
                // The digest.
                object(MEDIA_TYPE, otherDigest, SIZE, EMBEDDED), object(MEDIA_TYPE, SIZE, EMBEDDED),
                object(MEDIA_TYPE, "\"digest\":1", SIZE, EMBEDDED),
                object(MEDIA_TYPE, DIGEST.replace("sha256:", "SHA256:"), SIZE, EMBEDDED),
                object(MEDIA_TYPE, DIGEST, otherDigest, SIZE, EMBEDDED),
                object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED, "\"digeſt\":\"x\""),
                object(MEDIA_TYPE, DIGEST.replace("digest", "digeſt"), SIZE, EMBEDDED),
                // The size.
                object(MEDIA_TYPE, DIGEST, "\"size\":1", EMBEDDED), object(MEDIA_TYPE, DIGEST, EMBEDDED),
                object(MEDIA_TYPE, DIGEST, SIZE + ".0", EMBEDDED), object(MEDIA_TYPE, DIGEST, SIZE + "e0", EMBEDDED),
                object(MEDIA_TYPE, DIGEST, "\"size\":99999999999999999999", EMBEDDED),
                object(MEDIA_TYPE, DIGEST, "\"size\":\"" + CONFIGURATION.length + "\"", EMBEDDED),
                object(MEDIA_TYPE, DIGEST, SIZE, SIZE, EMBEDDED),
                object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED, "\"SIZE\":1"),
                object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED, "\"ſize\":1"),
                object(MEDIA_TYPE, DIGEST, SIZE.replace("size", "SIZE"), EMBEDDED),
                // The data.
                object(MEDIA_TYPE, DIGEST, SIZE, "\"data\":\"W10=\""),
                object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED, EMBEDDED),
                object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED, "\"data\":\"e30=\""),
                object(MEDIA_TYPE, DIGEST, SIZE, "\"data\":\"e30=\"", EMBEDDED),
                object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED.replace("data", "Data")),
                object(MEDIA_TYPE, DIGEST, SIZE, EMBEDDED, "\"DATA\":\"e30=\""), describedAs("!", "!"),
                // Without the padding, with a line break, and with bits left over.
                describedAs("e30", "{}"), describedAs("e30=\\n", "{}"), describedAs("e31=", "{}"),
                object(MEDIA_TYPE, DIGEST, SIZE, "\"data\":[123,125]"),
                object(MEDIA_TYPE, DIGEST, SIZE, "\"data\":null"), object(MEDIA_TYPE, DIGEST, SIZE, "\"data\":{}"));
        final var roots = Stream.of("{\"config\":" + GOOD + ",\"config\":" + GOOD + "}",
                "{\"config\":" + GOOD + ",\"config\":{}}", "{\"config\":1,\"config\":" + GOOD + "}",
                "{\"config\":" + GOOD + ",\"CONFIG\":{}}", "{\"Config\":" + GOOD + "}");
        return Stream.concat(configs.map(ManifestDocumentTest::manifest), roots);
    }

    /** A {@code config} that is true of the content, with this text in {@code data}. */
    private static String describedAs(final String data, final String content) {
        final var bytes = content.getBytes(UTF_8);
        return object(MEDIA_TYPE, "\"digest\":\"" + Digest.sha256Of(bytes) + "\"", "\"size\":" + bytes.length,
                "\"data\":\"" + data + "\"");
    }

    /** Each condition alone, and no name in another case or twice, of which a client would take the last. */
    @ParameterizedTest
    @MethodSource("undescribed")
    void refusesConfigurationThatIsNotDescribed(final String document) {
        assertRefused(UNDESCRIBED, document, true);
    }

    private static Stream<Arguments> elsewhere() {
        return Stream.of(Arguments.of(manifest(GOOD), false), Arguments.of("{\"layers\":[" + GOOD + "]}", true),
                Arguments.of("{\"layers\":{\"config\":" + GOOD + "}}", true),
                Arguments.of("{\"annotations\":" + GOOD + "}", true), Arguments.of(GOOD, true),
                Arguments.of(manifest("{\"a\":" + GOOD + "}"), true), Arguments.of(manifest("[" + GOOD + "]"), true),
                Arguments.of("{\"config\":" + GOOD + ",\"subject\":" + GOOD + "}", true));
    }

    /** Only directly in the {@code config} of the root of an image manifest. */
    @ParameterizedTest
    @MethodSource("elsewhere")
    void refusesEmbeddedConfigurationElsewhere(final String document, final boolean image) {
        assertRefused(DATA, document, image);
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"config\":{\"data\":\"W10=\",\"urls\":[]}}",
            "{\"config\":{\"data\":\"W10=\"},\"layers\":[{\"urls\":[]}]}" })
    void refusesExternalUrlsBesideEmbeddedConfiguration(final String document) {
        assertRefused(URLS, document, true);
    }

    /** What comes out of the blob with this content. */
    private static byte[] read(final byte[] content) throws IOException {
        try (var blob = ManifestDocument.blob(new ByteArrayInputStream(content))) {
            return blob.readAllBytes();
        }
    }

    private static void assertBlobRefused(final String reason, final String content) {
        final var bytes = content.getBytes(UTF_8);
        assertEquals(reason, assertThrows(RefusedContentException.class, () -> read(bytes)).getMessage());
    }

    private static void assertBlobPassed(final String content) throws IOException {
        // Each character is one byte, so that content which is no UTF-8 can be given too.
        final var bytes = content.getBytes(ISO_8859_1);
        assertArrayEquals(bytes, read(bytes));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"config\":{\"urls\":[\"https://example.org/c\"]}}", "{\"layers\":[{\"urls\":[]}]}",
            "{\"manifests\":[{\"urls\":null}]}", "{\"layers\":[{\"size\":1},{\"size\":1,\"urls\":[]}]}",
            "{\"a\":[1],\"layers\":[1,[],{\"urls\":[]}]}", "{\"CONFIG\":{\"URLS\":[]}}", "{\"Layers\":[{\"Urls\":[]}]}",
            "{\"layerſ\":[{\"urlſ\":[]}]}", "{\"manifeſtſ\":[{\"urls\":[]}]}",
            "{\"\\u006cayers\":[{\"\\u0075rls\":[]}]}", "{\"config\":{},\"config\":{\"urls\":[]}}",
            "{\"config\":{\"urls\":[]},\"config\":{}}", "{\"layers\":[],\"layers\":[{\"urls\":[]}]}",
            "{\"config\":[{\"urls\":[]}]}", "{\"layers\":{\"urls\":[]}}", "{\"manifests\":{\"urls\":[]}}",
            "{\"config\":{\"data\":\"e30=\",\"urls\":[]}}", "{\"config\":{\"a\":{\"b\":1},\"urls\":[]}}",
            " \t\r\n{ \"config\" : { \"urls\" : [] } }", "{\"config\":{\"urls\":[]}} " })
    void refusesBlobWithExternalUrls(final String content) {
        assertBlobRefused(BLOB_URLS, content);
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"config\":{\"data\":\"eyJhIjoxfQ==\"}}", "{\"layers\":[{\"data\":\"\"}]}",
            "{\"manifests\":[{\"data\":\"eyJsYXllcnMiOltdfQ==\"}]}", "{\"config\":{\"data\":null}}",
            "{\"config\":{\"data\":[123,125]}}", "{\"config\":{\"data\":{}}}", "{\"Config\":{\"DATA\":\"W10=\"}}",
            "{\"config\":{\"data\":\"e30=\",\"data\":\"W10=\"}}", "{\"layers\":[{\"data\":\"e30=\"},{\"data\":1}]}" })
    void refusesBlobWithEmbeddedContent(final String content) {
        assertBlobRefused(BLOB_DATA, content);
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"config\":{\"Labels\":{\"urls\":\"x\",\"data\":\"y\"}}}",
            "{\"predicate\":{\"metadata\":{\"data\":\"eA==\"}}}", "{\"urls\":[1],\"data\":\"x\"}",
            "{\"subject\":{\"urls\":[]}}", "{\"a\":{\"layers\":[{\"urls\":[]}]}}", "{\"layers\":[[{\"urls\":[]}]]}",
            "{\"config\":{\"a\":[{\"urls\":[]}]}}", "{\"configs\":{\"urls\":[]}}", "{\"layers\":[\"urls\",\"data\"]}",
            "{\"config\":{\"data\":\"e30=\"},\"layers\":[{\"data\":\"e30=\"}],\"manifests\":[]}",
            "{\"config\":{}}{\"config\":{\"urls\":[]}}", " [{\"config\":{\"urls\":[]}}]", "{{ .Values.urls }}", "",
            "\37\213\b\0\377\"config\":{\"urls\":" })
    void passesBlobOn(final String content) throws IOException {
        assertBlobPassed(content);
    }

    /** Any root that only begins after the head, which is read as JSON then. */
    @ParameterizedTest
    @ValueSource(strings = { "[{\"urls\":[]}]", "[[{\"urls\":[]}]]", "{\"a\":[{\"urls\":[]}]}", "1", "\"urls\"" })
    void passesOtherRootOnAfterMuchWhiteSpace(final String content) throws IOException {
        assertBlobPassed(" ".repeat(10_000) + content);
    }

    /** What containerd reads as a manifest however large, deep or late it is. */
    @Test
    void refusesHiddenManifestOfAnyShape() {
        final var hidden = "\"layers\":[{\"urls\":[\"https://example.org/l\"]}]";
        final var large = "\"annotations\":{\"a\":\"" + "x".repeat(3 << 20) + "\"}";
        assertBlobRefused(BLOB_URLS, "{" + large + "," + hidden + "}");
        assertBlobRefused(BLOB_URLS, "{" + hidden + "," + large + "}");
        assertBlobRefused(BLOB_URLS, " ".repeat(2 << 20) + "{" + hidden + "}");
        assertBlobRefused(BLOB_DATA, "{\"manifests\":[{\"size\":2,\"data\":\"e30K\"}]}");

        final var deep = ("{\"a\":" + "[".repeat(100) + "]".repeat(100) + "," + hidden + "}").getBytes(UTF_8);
        assertThrows(RefusedDocumentException.class, () -> read(deep));
        final var invalid = ("{\"a\":\"\377\"," + hidden + "}").getBytes(ISO_8859_1);
        assertThrows(RefusedDocumentException.class, () -> read(invalid));
    }

    /** A configuration that its type, digest and size describe can still be read as a manifest. */
    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = { "{\"layers\":[{\"urls\":[]}]} | A member \"urls\" as in a manifest",
                    "{\"config\":{\"data\":\"W10=\"}} | A member \"data\" as in a manifest, other than \"e30=\"",
                    "{\"a\": | JSON that is not well-formed" })
    void refusesEmbeddedConfigurationThatIsRefusedAsBlob(final String content, final String reason) {
        final var data = Base64.getEncoder().encodeToString(content.getBytes(UTF_8));

        assertRefused(reason, manifest(describedAs(data, content)), true);
    }
}
