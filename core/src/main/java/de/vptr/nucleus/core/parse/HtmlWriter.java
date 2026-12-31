package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import de.vptr.nucleus.core.digest.RefusedContentException;

/**
 * Writes HTML in UTF-8, up to a limit. Markup is written as given, so only fixed text of nucleus's own may be markup;
 * everything else goes through {@link #text} or {@link #attribute}, which escape it and take at most {@link #MAX_TEXT}
 * characters at once. A write that would pass the limit fails. nucleus only writes HTML and never reads it.
 */
public final class HtmlWriter {

    /** The most that any writer gives out. */
    public static final long MAX_BYTES = 16L << 20;

    /**
     * The most characters of one text or value, before escaping: escaping multiplies them, and the limit in bytes is
     * checked only after that.
     */
    public static final int MAX_TEXT = 64 << 10;

    private final ByteArrayOutputStream written = new ByteArrayOutputStream();
    private final long maxBytes;

    /** Takes at most {@code maxBytes} bytes, and never more than {@link #MAX_BYTES}. */
    public HtmlWriter(final long maxBytes) {
        this.maxBytes = Math.min(maxBytes, MAX_BYTES);
    }

    /** Writes markup as it is. */
    public HtmlWriter markup(final String fixed) throws IOException {
        return this.write(fixed.getBytes(UTF_8));
    }

    /** Writes a text between tags. */
    public HtmlWriter text(final String text) throws IOException {
        if (text.length() > MAX_TEXT) {
            throw new RefusedContentException("A text of the HTML document is larger than allowed");
        }
        return this.markup(escaped(text));
    }

    /** Writes a space and {@code name="value"} inside a start tag. The name is markup, the value is escaped. */
    public HtmlWriter attribute(final String name, final String value) throws IOException {
        return this.markup(" " + name + "=\"").text(value).markup("\"");
    }

    /** All that was written. */
    public byte[] toByteArray() {
        return this.written.toByteArray();
    }

    private HtmlWriter write(final byte[] bytes) throws IOException {
        if (this.written.size() + (long) bytes.length > this.maxBytes) {
            throw new RefusedContentException("The HTML document is larger than allowed");
        }
        this.written.writeBytes(bytes);
        return this;
    }

    private static String escaped(final String text) {
        // The ampersand first, or those of the other references would be escaped again.
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'",
                "&#39;");
    }
}
