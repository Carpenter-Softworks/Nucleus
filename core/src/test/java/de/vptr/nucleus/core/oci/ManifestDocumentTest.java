package de.vptr.nucleus.core.oci;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ManifestDocumentTest {

    private static final String NOT_AN_OBJECT = "not a manifest that is one JSON object";
    private static final String URLS = "a manifest with a member \"urls\"";
    private static final String DATA = "a manifest with a member \"data\" other than \"e30=\"";

    private static Optional<String> refusal(final String document) {
        return ManifestDocument.refusal(document.getBytes(UTF_8));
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
        assertEquals(Optional.empty(), refusal(document));
    }

    private static Stream<String> noObjects() {
        return Stream.of("", " ", "[]", "[{}]", "\"text\"", "1", "null", "{}{}", "{} x", "{}]", "{\"a\":1", "{\"data\"",
                "{\"data\":", "{\"data\":\"e30=\"", "{\"a\":{}", "{\"a\"", "<html></html>", nested(101));
    }

    @ParameterizedTest
    @MethodSource("noObjects")
    void refusesWhatIsNotOneObject(final String document) {
        assertEquals(Optional.of(NOT_AN_OBJECT), refusal(document));
    }

    /** As the parser decodes the name, at every depth and at every occurrence. */
    @ParameterizedTest
    @ValueSource(strings = { "{\"urls\":[]}", "{\"layers\":[{\"urls\":[\"https://example.org/layer\"]}]}",
            "{\"a\":[[{\"b\":{\"urls\":null}}]]}", "{\"annotations\":{\"urls\":\"x\"}}", "{\"URLs\":1}", "{\"Urls\":1}",
            "{\"urlſ\":1}", "{\"\\u0075rls\":1}", "{\"a\":{\"urls\":1,\"urls\":2}}",
            "{\"a\":1,\"layers\":[{},{\"urls\":[]}]}" })
    void refusesExternalUrls(final String document) {
        assertEquals(Optional.of(URLS), refusal(document));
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
        assertEquals(Optional.of(DATA), refusal(document));
    }

    /** The empty object hides nothing that comes after it. */
    @Test
    void refusesExternalUrlsAfterEmptyObject() {
        assertEquals(Optional.of(URLS), refusal("{\"config\":{\"data\":\"e30=\",\"urls\":[]}}"));
    }
}
