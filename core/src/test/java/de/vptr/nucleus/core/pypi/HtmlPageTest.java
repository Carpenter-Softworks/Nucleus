package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.pypi.Pages.KEPT;
import static de.vptr.nucleus.core.pypi.Pages.PUBLIC_URL;
import static de.vptr.nucleus.core.pypi.Pages.page;
import static de.vptr.nucleus.core.pypi.Pages.stream;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.HtmlWriter;

class HtmlPageTest {

    static Stream<Arguments> leftOut() {
        return Pages.leftOut();
    }

    static List<String> noListOfFiles() {
        return Pages.noListOfFiles();
    }

    @ParameterizedTest
    @CsvSource({ "demo.json,demo.html", "relative.json,relative.html" })
    void writesThePageOfTheFixtures(final String upstream, final String expected) throws IOException {
        try (var html = html(new ByteArrayInputStream(Pages.fixture(upstream)), Long.MAX_VALUE)) {
            final var bytes = html.readAllBytes();
            assertArrayEquals(Pages.fixture(expected), bytes, () -> new String(bytes, UTF_8));
            assertEquals(-1, html.read());
        }
    }

    @Test
    void readsByteByByteAsInBlocks() throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var html = html(new ByteArrayInputStream(Pages.fixture("demo.json")), Long.MAX_VALUE)) {
            for (var next = html.read(); next >= 0; next = html.read()) {
                bytes.write(next);
            }
        }
        assertArrayEquals(Pages.fixture("demo.html"), bytes.toByteArray());
    }

    @ParameterizedTest
    @MethodSource("leftOut")
    void leavesOutEntryWithoutFileName(final String upstream, final int kept) throws IOException {
        final var anchor = "    <a href=\"https://nucleus.example.org/pypi/demo/kept-1.0.tar.gz\">"
                + "kept-1.0.tar.gz</a><br />\n";
        final var html = written(upstream);
        assertTrue(html.contains("<h1>Links for demo</h1>\n" + anchor.repeat(kept) + "  </body>\n"), html);
    }

    @Test
    void takesAsManyBytesAsAllowedAndNoMore() throws IOException {
        final var upstream = page(KEPT, KEPT);
        final var size = written(upstream).getBytes(UTF_8).length;
        try (var html = html(stream(upstream), size)) {
            assertEquals(size, html.readAllBytes().length);
        }
        try (var html = html(stream(upstream), size - 1L)) {
            final var failure = assertThrows(RefusedContentException.class, html::read);
            assertEquals("The HTML document is larger than allowed", failure.getMessage());
        }
    }

    @Test
    void holdsOneLimitForTheWholePageAboveTheWritersMost() throws IOException {
        final var longest = "&".repeat(HtmlWriter.MAX_TEXT);
        final var entry =
                "{\"filename\":\"kept-1.0.tar.gz\",\"provenance\":\"" + "a".repeat(HtmlWriter.MAX_TEXT) + "\"}";
        final var files = page(Collections.nCopies(255, entry).toArray(String[]::new));
        // The list stays below the most by less than the reason in the head takes.
        final var size = written(files).length();
        assertTrue(size <= HtmlWriter.MAX_BYTES && size > HtmlWriter.MAX_BYTES - 5 * HtmlWriter.MAX_TEXT);
        final var upstream =
                files.substring(0, files.length() - 1) + ",\"project-status\":{\"reason\":\"" + longest + "\"}}";
        final var failure = assertThrows(RefusedContentException.class, () -> written(upstream));
        assertEquals("The HTML document is larger than allowed", failure.getMessage());
    }

    @Test
    void refusesValueThatIsTooLong() {
        final var entry = "{\"filename\":\"kept-1.0.tar.gz\",\"requires-python\":\""
                + "&".repeat(HtmlWriter.MAX_TEXT + 1) + "\"}";
        final var failure = assertThrows(RefusedContentException.class, () -> written(page(entry)));
        assertEquals("A text of the HTML document is larger than allowed", failure.getMessage());
    }

    @Test
    void refusesEntriesBeyondTheLimitWhileItReadsThem() throws IOException {
        // The page breaks off, which only a reading that goes on past the limit would reach.
        try (var html = html(stream("{\"files\":[" + (KEPT + ",").repeat(10)), 100)) {
            final var failure = assertThrows(RefusedContentException.class, html::read);
            assertEquals("The HTML document is larger than allowed", failure.getMessage());
        }
    }

    @ParameterizedTest
    @MethodSource("noListOfFiles")
    void refusesFilesThatListNoEntries(final String upstream) {
        final var failure = assertThrows(RefusedContentException.class, () -> written(upstream));
        assertEquals("The page does not list its files as objects", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "{\"files\":[{}", "{\"files\":[]}{}" })
    void givesNoByteOfPageThatFailed(final String upstream) throws IOException {
        final var document = stream(upstream);
        try (var html = html(document, Long.MAX_VALUE)) {
            assertThrows(IOException.class, html::read);
            final var again = assertThrows(IOException.class, html::read);
            assertEquals("The page could not be built", again.getMessage());
        }
    }

    @Test
    void closingUnreadClosesTheUpstreamAndReadsNothing() throws IOException {
        final var closed = new AtomicInteger();
        final var upstream = new ByteArrayInputStream(page(KEPT).getBytes(UTF_8)) {
            @Override
            public void close() {
                closed.incrementAndGet();
            }
        };
        html(upstream, Long.MAX_VALUE).close();
        assertEquals(1, closed.get());
        assertEquals(page(KEPT).length(), upstream.available());
    }

    private static HtmlPage html(final InputStream upstream, final long maxBytes) {
        return new HtmlPage(upstream, maxBytes, PUBLIC_URL, "demo");
    }

    private static String written(final String upstream) throws IOException {
        try (var html = html(stream(upstream), Long.MAX_VALUE)) {
            return new String(html.readAllBytes(), UTF_8);
        }
    }
}
