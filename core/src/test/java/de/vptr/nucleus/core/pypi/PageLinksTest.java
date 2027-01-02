package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.pypi.Pages.PUBLIC_URL;
import static de.vptr.nucleus.core.pypi.Pages.page;
import static de.vptr.nucleus.core.pypi.Pages.stream;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.parse.RewrittenJson;

class PageLinksTest {

    static Stream<Arguments> leftOut() {
        return Pages.leftOut();
    }

    static List<String> noListOfFiles() {
        return Pages.noListOfFiles();
    }

    private static final String LINK = "\"url\":\"https://nucleus.example.org/pypi/demo/a\"";
    /** What nucleus writes at the end of an entry named {@code a} without metadata. */
    private static final String END = "," + LINK + ",\"core-metadata\":false}";

    @ParameterizedTest
    @CsvSource({ "demo.json,demo.expected.json", "relative.json,relative.expected.json" })
    void rewritesAsTheFixtures(final String upstream, final String expected) throws IOException {
        try (var rewritten = rewriting(new ByteArrayInputStream(Pages.fixture(upstream)))) {
            final var bytes = new ByteArrayOutputStream();
            rewritten.transferTo(bytes);
            bytes.write('\n');
            assertArrayEquals(Pages.fixture(expected), bytes.toByteArray(), () -> bytes.toString(UTF_8));
        }
    }

    @Test
    void rewritesEveryFilesAndEveryNameInAnEntry() throws IOException {
        final var entry = "{\"url\":1,\"filename\":\"a\",\"url\":\"u\",\"core-metadata\":{\"md5\":[]},"
                + "\"core-metadata\":true,\"dist-info-metadata\":[{}],\"data-dist-info-metadata\":{\"a\":{}}}";
        final var written = "{\"filename\":\"a\"" + END;
        assertEquals("{\"files\":[" + written + "],\"files\":[" + written + "," + written + "]}",
                rewritten("{\"files\":[" + entry + "],\"files\":[" + entry + "," + entry + "]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"url\":\"u\",\"core-metadata\":true}", "{\"other\":{\"files\":[1,{\"url\":\"u\"}]}}",
            "{\"meta\":{\"files\":1}}", "{\"a\":[{\"url\":\"u\"}]}", "{\"Files\":[{\"url\":\"u\"}]}",
            "{\"a\":[[{\"files\":[1]}]],\"files\":[]}", "{\"versions\":[\"files\"]}" })
    void leavesTheSameNamesElsewhere(final String document) throws IOException {
        assertEquals(document, rewritten(document));
    }

    @Test
    void leavesTheSameNamesDeeperInAnEntry() throws IOException {
        final var deeper = "\"x\":{\"url\":\"u\",\"core-metadata\":true,\"filename\":\"b\",\"hashes\":{\"md5\":1},"
                + "\"files\":[1,{}]},\"y\":[{\"url\":\"u\"},[]],\"hashes\":[\"md5\"],\"z\":{\"hashes\":{}}";
        assertEquals("{\"files\":[{\"filename\":\"a\"," + deeper + END + "]}",
                rewritten(page("{\"filename\":\"a\"," + deeper + "}")));
    }

    /** The name that counts for the link is the last one, and it stays where it was. */
    @Test
    void linksByTheLastFileName() throws IOException {
        assertEquals("{\"files\":[{\"filename\":\"a,b\",\"filename\":\"a\"" + END + "]}",
                rewritten(page("{\"filename\":\"a,b\",\"filename\":\"a\"}")));
    }

    @ParameterizedTest
    @MethodSource("leftOut")
    void leavesOutEntryWithoutFileName(final String upstream, final int kept) throws IOException {
        final var written = "{\"filename\":\"kept-1.0.tar.gz\",\"url\":"
                + "\"https://nucleus.example.org/pypi/demo/kept-1.0.tar.gz\",\"core-metadata\":false}";
        assertEquals("{\"files\":[" + String.join(",", Collections.nCopies(kept, written)) + "]}", rewritten(upstream));
    }

    @Test
    void linksEachFileByWhereThePageHasIt() throws IOException {
        final var base = URI.create("https://files.example.org/packages/");
        final var document = page("{\"filename\":\"demo-1.0.tar.gz\",\"url\":\"" + base + "ab/demo-1.0.tar.gz\"}",
                "{\"filename\":\"demo-2.0.tar.gz\",\"url\":\"https://files.example.org/demo-2.0.tar.gz\"}");

        assertEquals(page(
                "{\"filename\":\"demo-1.0.tar.gz\",\"url\":\"" + PUBLIC_URL
                        + "-/files/ab/demo-1.0.tar.gz\",\"core-metadata\":false}",
                "{\"filename\":\"demo-2.0.tar.gz\",\"url\":\"" + PUBLIC_URL
                        + "demo/demo-2.0.tar.gz\",\"core-metadata\":false}"),
                rewritten(document, Optional.of(base)));
    }

    @Test
    void namesTheMetadataDigestsFromTheWeakestOn() throws IOException {
        final var sha256 = "a".repeat(64);
        final var md5 = "b".repeat(32);
        final var metadata = "{\"sha256\":\"" + sha256 + "\",\"MD5\":\"" + md5 + "\",\"x\":1}";
        assertEquals(
                "{\"files\":[{\"filename\":\"a\"," + LINK + ",\"core-metadata\":{\"md5\":\"" + md5 + "\",\"sha256\":\""
                        + sha256 + "\"}}]}",
                rewritten(page("{\"filename\":\"a\",\"core-metadata\":" + metadata + "}")));
    }

    /** The held entry gives the same bytes as a generator that writes it into the document. */
    @Test
    void writesHeldEntryAsDirectWritingDoes() throws IOException {
        final var members = "\"filename\":\"a\",\"é€𝄞\":\"é€𝄞 \\ud800 \\udc00 \\ud834\\udd1e \\u0000\\n\\\"/\\\\\","
                + "\"n\":[1E400,-0,1.0,0.10,12345678901234567890123,true,null,{},[]],\"long\":\"" + "é𝄞".repeat(2000)
                + "\"";
        final var direct = new ByteArrayOutputStream();
        try (var parser = Parsers.json(stream("{\"files\":[{" + members + END + ",{" + members + END + "]}"));
                var generator = Parsers.jsonWriter(direct)) {
            while (parser.nextToken() != null) {
                RewrittenJson.copy(parser, generator);
            }
        }
        final var page = page("{" + members + "}", "{" + members + "}");
        try (var rewritten = rewriting(stream(page))) {
            assertArrayEquals(direct.toByteArray(), rewritten.readAllBytes());
        }
    }

    @Test
    void holdsAnEntryOfTheLargestSizeAndNoMore() throws IOException {
        final var frame = "{\"filename\":\"a\",\"x\":\"\"" + END;
        final var fill = PageLinks.MAX_ENTRY - frame.length();
        final var largest = rewritten(page("{\"filename\":\"a\",\"x\":\"" + "b".repeat(fill) + "\"}"));
        assertEquals(PageLinks.MAX_ENTRY, largest.length() - "{\"files\":[]}".length());
        assertTooLarge(page("{\"filename\":\"a\",\"x\":\"" + "b".repeat(fill + 1) + "\"}"));
    }

    @Test
    void refusesAnEntryTooLargeBeforeItsEnd() {
        assertTooLarge("{\"files\":[{\"x\":[\"" + "b".repeat(PageLinks.MAX_ENTRY) + "\",");
    }

    @Test
    void countsNoMemberThatItLeavesOut() throws IOException {
        final var url = "\"url\":\"" + "u".repeat(PageLinks.MAX_ENTRY) + "\"";
        assertEquals("{\"files\":[{\"filename\":\"a\"" + END + "]}",
                rewritten(page("{" + url + ",\"filename\":\"a\"}")));
    }

    @ParameterizedTest
    @MethodSource("noListOfFiles")
    void refusesFilesThatListNoEntries(final String document) {
        final var failure = assertThrows(RefusedContentException.class, () -> rewritten(document));
        assertEquals("The page does not list its files as objects", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "1", "{\"files\":[{\"filename\":", "{\"files\":[{\"url\":",
            "{\"files\":[{\"filename\":\"a\"}", "{\"files\":[{\"core-metadata\":{", "{\"files\":[]}{}" })
    void failsOnPageThatIsNotOneObject(final String document) {
        assertThrows(RefusedContentException.class, () -> rewritten(document));
    }

    private static void assertTooLarge(final String document) {
        final var failure = assertThrows(RefusedContentException.class, () -> rewritten(document));
        assertEquals("An entry of the page is larger than allowed", failure.getMessage());
    }

    private static RewrittenJson rewriting(final InputStream document) throws IOException {
        return rewriting(document, Optional.empty());
    }

    private static RewrittenJson rewriting(final InputStream document, final Optional<URI> base) throws IOException {
        final var page = URI.create("https://index.example.org/simple/demo/");
        return new RewrittenJson(document, Long.MAX_VALUE,
                new PageLinks(new FileLinks(PUBLIC_URL, base, page, "demo")));
    }

    private static String rewritten(final String document) throws IOException {
        return rewritten(document, Optional.empty());
    }

    private static String rewritten(final String document, final Optional<URI> base) throws IOException {
        try (var rewritten = rewriting(stream(document), base)) {
            return new String(rewritten.readAllBytes(), UTF_8);
        }
    }
}
