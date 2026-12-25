package de.vptr.nucleus.app.fill;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;

/**
 * What a server put on the wire for a client, from the first byte of a response.
 *
 * @param raw
 *            one character for each byte
 */
record Capture(String raw) {

    static final String BLANK_LINE = "\r\n\r\n";

    /** The strong tag that verified content gets. */
    static String tag(final byte[] content) {
        try {
            return "\"" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)) + "\"";
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    String status() {
        return this.raw.lines().findFirst().orElse("");
    }

    String body() {
        return this.raw.substring(this.raw.indexOf(BLANK_LINE) + BLANK_LINE.length());
    }

    /** The header fields by name in lower case. Fails if there are two of one name. */
    Map<String, String> headers() {
        final var headers = new HashMap<String, String>();
        this.raw.substring(0, this.raw.indexOf(BLANK_LINE)).lines().skip(1).forEach(line -> {
            final var colon = line.indexOf(':');
            final var name = line.substring(0, colon).toLowerCase(Locale.ROOT);
            assertNull(headers.put(name, line.substring(colon + 1).strip()), () -> "two fields " + name);
        });
        return headers;
    }

    int contentLength() {
        final var length = this.headers().get("content-length");
        assertNotNull(length, "no Content-Length");
        return Integer.parseInt(length);
    }

    /**
     * Checks that this is a 200 with the whole content, and with the header fields of content that was still arriving
     * or with those of verified content, and no others.
     */
    void assertComplete(final byte[] content) {
        assertEquals("HTTP/1.1 200 OK", this.status());
        final var arriving = Map.of("content-length", Integer.toString(content.length));
        if (!arriving.equals(this.headers())) {
            assertEquals(verified(content, 0, content.length), this.headers());
        }
        assertArrayEquals(content, this.bodyBytes());
    }

    /** Checks that this is a 206 with the bytes {@code from} to before {@code to} of the content. */
    void assertPart(final byte[] content, final int from, final int to) {
        assertEquals("HTTP/1.1 206 Partial Content", this.status());
        assertEquals(verified(content, from, to), this.headers());
        assertArrayEquals(Arrays.copyOfRange(content, from, to), this.bodyBytes());
    }

    /**
     * Checks that this content is cut off, that its declared length was that of the whole, and that nothing but content
     * followed the head.
     */
    void assertCutOffWithin(final byte[] content) {
        this.assertCutOff();
        assertEquals(content.length, this.contentLength());
        this.assertBeginningOf(content);
    }

    /**
     * Checks that every client can tell that this content is not complete, and that nothing was said that would let one
     * continue it. That the connection was closed after it is for the one who made the capture to see.
     */
    void assertCutOff() {
        assertTrue(this.raw.startsWith("HTTP/1.1 200 "), "status");
        assertFalse(this.headers().containsKey("etag"), "ETag");
        assertFalse(this.headers().containsKey("accept-ranges"), "Accept-Ranges");
        this.assertUnfinished();
    }

    /**
     * Checks that stored content, which was verified when the response began and so has its validator, is cut off
     * within the bytes {@code from} to before {@code to}.
     */
    void assertStoredCutOff(final byte[] content, final int from, final int to) {
        assertEquals(to - from == content.length ? "HTTP/1.1 200 OK" : "HTTP/1.1 206 Partial Content", this.status());
        assertEquals(verified(content, from, to), this.headers());
        this.assertUnfinished();
        this.assertBeginningOf(Arrays.copyOfRange(content, from, to));
    }

    private void assertUnfinished() {
        assertFalse(this.headers().containsKey("transfer-encoding"), "Transfer-Encoding");
        assertTrue(this.body().length() < this.contentLength(), "nothing is missing");
        assertFalse(this.raw.endsWith("0" + BLANK_LINE), "ends like a chunked response");
    }

    private void assertBeginningOf(final byte[] content) {
        final var body = this.bodyBytes();
        assertArrayEquals(Arrays.copyOf(content, body.length), body);
    }

    private byte[] bodyBytes() {
        return this.body().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Map<String, String> verified(final byte[] content, final int from, final int to) {
        final var headers = new HashMap<>(
                Map.of("content-length", Integer.toString(to - from), "accept-ranges", "bytes", "etag", tag(content)));
        if (to - from < content.length) {
            headers.put("content-range", "bytes %d-%d/%d".formatted(from, to - 1, content.length));
        }
        return headers;
    }
}
