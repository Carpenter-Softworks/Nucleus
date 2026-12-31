package de.vptr.nucleus.core.oci;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

class ManifestDocumentTest {

    private static final String URLS = "A member \"urls\"";
    private static final String DATA = "A member \"data\" other than \"e30=\"";

    private static void check(final String document) throws IOException {
        ManifestDocument.check(document.getBytes(UTF_8));
    }

    private static void assertRefused(final String reason, final String document) {
        assertEquals(reason, assertThrows(RefusedContentException.class, () -> check(document)).getMessage());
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

    @ParameterizedTest
    @MethodSource("served")
    void acceptsOneObject(final String document) {
        assertDoesNotThrow(() -> check(document));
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
        final var refusal = assertThrows(RefusedDocumentException.class, () -> check(document));
        assertEquals("JSON that is not well-formed", refusal.getMessage());
    }

    @Test
    void refusesDeepNesting() {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> check(nested(101)));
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

    /** Only the empty object passes, in its one usual spelling; clients also decode an array of numbers. */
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
}
