package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;

import org.junit.jupiter.api.Test;

class HtmlWriterTest {

    @Test
    void writesMarkupAsGivenAndEscapesTheRest() throws IOException {
        final var html = new HtmlWriter(HtmlWriter.MAX_BYTES).markup("<a").attribute("href", "a&b<c>d\"e'f").markup(">")
                .text("&amp;<\"'>é𝄞").markup("</a>");
        assertEquals("<a href=\"a&amp;b&lt;c&gt;d&quot;e&#39;f\">&amp;amp;&lt;&quot;&#39;&gt;é𝄞</a>", written(html));
    }

    @Test
    void appendsWhatAnotherWriterHolds() throws IOException {
        final var part = new HtmlWriter(100).text("<é>");
        assertEquals("a&lt;é&gt;", written(new HtmlWriter(100).markup("a").append(part)));
    }

    @Test
    void takesAsManyBytesAsAllowedAndNoMore() throws IOException {
        final var html = new HtmlWriter(6).markup("é").text("<");
        assertEquals("é&lt;", written(html));
        final var failure = assertThrows(IOException.class, () -> html.markup("a"));
        assertEquals("The HTML document is larger than allowed", failure.getMessage());
        assertEquals("é&lt;", written(html));
        assertThrows(IOException.class, () -> new HtmlWriter(5).markup("é").text("<"));
        assertThrows(IOException.class, () -> new HtmlWriter(5).append(html));
    }

    @Test
    void takesNeverMoreThanItsOwnMost() throws IOException {
        final var most = "a".repeat(Math.toIntExact(HtmlWriter.MAX_BYTES));
        final var html = new HtmlWriter(Long.MAX_VALUE).markup(most);
        assertEquals(HtmlWriter.MAX_BYTES, html.toByteArray().length);
        assertThrows(IOException.class, () -> html.markup("a"));
    }

    private static String written(final HtmlWriter html) {
        return new String(html.toByteArray(), UTF_8);
    }
}
