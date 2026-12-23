package de.vptr.nucleus.app.fill;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * What a server put on the wire for a client, from the first byte of a response.
 *
 * @param raw
 *            one character for each byte
 */
record Capture(String raw) {

    static final String BLANK_LINE = "\r\n\r\n";

    String body() {
        return this.raw.substring(this.raw.indexOf(BLANK_LINE) + BLANK_LINE.length());
    }

    /** The values of a header, given in lower case. */
    private List<String> header(final String name) {
        return this.raw.substring(0, this.raw.indexOf(BLANK_LINE)).lines()
                .filter(line -> line.toLowerCase(Locale.ROOT).startsWith(name + ":"))
                .map(line -> line.substring(name.length() + 1).strip()).toList();
    }

    int contentLength() {
        return Integer.parseInt(this.header("content-length").getFirst());
    }

    /** Checks that this is a 200 with the whole content and no other header than its length. */
    void assertComplete(final byte[] content) {
        final var head = "HTTP/1.1 200 OK\r\nContent-Length: " + content.length + BLANK_LINE;
        assertTrue(this.raw.startsWith(head), () -> this.raw.substring(0, Math.min(this.raw.length(), 200)));
        assertArrayEquals(content, this.body().getBytes(StandardCharsets.ISO_8859_1));
    }

    /**
     * Checks that this content is cut off, that its declared length was that of the whole, and that nothing but content
     * followed the head.
     */
    void assertCutOffWithin(final byte[] content) {
        this.assertCutOff();
        assertEquals(content.length, this.contentLength());
        final var body = this.body().getBytes(StandardCharsets.ISO_8859_1);
        assertArrayEquals(Arrays.copyOf(content, body.length), body);
    }

    /**
     * Checks that every client can tell that this content is not complete. That the connection was closed after it is
     * for the one who made the capture to see.
     */
    void assertCutOff() {
        assertTrue(this.raw.startsWith("HTTP/1.1 200 "), "status");
        assertEquals(List.of(), this.header("transfer-encoding"), "Transfer-Encoding");
        assertEquals(1, this.header("content-length").size(), "number of Content-Length headers");
        assertTrue(this.body().length() < this.contentLength(), "nothing is missing");
        assertFalse(this.raw.endsWith("0" + BLANK_LINE), "ends like a chunked response");
    }
}
