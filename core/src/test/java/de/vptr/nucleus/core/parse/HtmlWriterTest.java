package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import de.vptr.nucleus.core.digest.RefusedContentException;

class HtmlWriterTest {

    @Test
    void writesMarkupAsGivenAndEscapesTheRest() throws IOException {
        final var html = new HtmlWriter(HtmlWriter.MAX_BYTES).markup("<a").attribute("href", "a&b<c>d\"e'f").markup(">")
                .text("&amp;<\"'>é𝄞").markup("</a>");
        assertEquals("<a href=\"a&amp;b&lt;c&gt;d&quot;e&#39;f\">&amp;amp;&lt;&quot;&#39;&gt;é𝄞</a>", written(html));
    }

    @Test
    void takesTextAsLongAsAllowedAndNoLonger() throws IOException {
        final var most = "a".repeat(HtmlWriter.MAX_TEXT);
        final var html = new HtmlWriter(HtmlWriter.MAX_BYTES).text(most).attribute("a", most);
        assertEquals(most + " a=\"" + most + "\"", written(html));
        for (final Executable write : List.<Executable>of(() -> html.text(most + "a"),
                () -> html.attribute("a", most + "a"))) {
            final var failure = assertThrows(RefusedContentException.class, write);
            assertEquals("A text of the HTML document is larger than allowed", failure.getMessage());
        }
    }

    @Test
    void takesAsManyBytesAsAllowedAndNoMore() throws IOException {
        final var html = new HtmlWriter(6).markup("é").text("<");
        assertEquals("é&lt;", written(html));
        final var failure = assertThrows(RefusedContentException.class, () -> html.markup("a"));
        assertEquals("The HTML document is larger than allowed", failure.getMessage());
        assertEquals("é&lt;", written(html));
        assertThrows(RefusedContentException.class, () -> new HtmlWriter(5).markup("é").text("<"));
    }

    @Test
    void takesNeverMoreThanItsOwnMost() throws IOException {
        final var most = "a".repeat(Math.toIntExact(HtmlWriter.MAX_BYTES));
        final var html = new HtmlWriter(Long.MAX_VALUE).markup(most);
        assertEquals(HtmlWriter.MAX_BYTES, html.toByteArray().length);
        assertThrows(RefusedContentException.class, () -> html.markup("a"));
    }

    private static String written(final HtmlWriter html) {
        return new String(html.toByteArray(), UTF_8);
    }
}
