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
import java.util.regex.Pattern;

/**
 * What a server put on the wire for a client, from the first byte of a response.
 *
 * @param raw
 *            one character for each byte
 */
public record Capture(String raw) {

    static final String BLANK_LINE = "\r\n\r\n";
    /** The tag that content gets while it arrives, a new one for each response. */
    private static final Pattern ARRIVING = Pattern.compile("\"arriving-[0-9a-f-]{36}\"");

    /**
     * The header fields of every response with content, or about it: the {@code others}, and those against running it.
     */
    public static Map<String, String> ofContent(final Map<String, String> others) {
        final var headers = new HashMap<>(others);
        headers.put("x-content-type-options", "nosniff");
        headers.put("content-security-policy", "default-src 'none'; sandbox");
        headers.put("content-disposition", "attachment");
        headers.put("cross-origin-resource-policy", "same-origin");
        return headers;
    }

    /** The strong tag that verified content gets. */
    public static String tag(final byte[] content) {
        try {
            return "\"" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)) + "\"";
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public String status() {
        return this.raw.lines().findFirst().orElse("");
    }

    public String body() {
        return this.raw.substring(this.raw.indexOf(BLANK_LINE) + BLANK_LINE.length());
    }

    /** The header fields by name in lower case. Fails if there are two of one name. */
    public Map<String, String> headers() {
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
    public void assertComplete(final byte[] content) {
        assertEquals("HTTP/1.1 200 OK", this.status());
        if (tag(content).equals(this.headers().get("etag"))) {
            assertEquals(verified(content, 0, content.length), this.headers());
        } else {
            this.assertArriving(content, Map.of());
        }
        assertArrayEquals(content, this.bodyBytes());
    }

    /**
     * Checks that the header fields are those of content that was still arriving, and the {@code others}, and that a
     * client cannot continue the content with a part of a later response.
     */
    public void assertArriving(final byte[] content, final Map<String, String> others) {
        final var headers = this.headers();
        final var tag = headers.remove("etag");
        assertNotNull(tag, "no ETag");
        assertTrue(ARRIVING.matcher(tag).matches(), tag);
        final var expected = ofContent(others);
        // Whatever the adapter said.
        expected.put("cache-control", "no-store");
        expected.put("content-length", Integer.toString(content.length));
        assertEquals(expected, headers);
    }

    /** Checks that this is a 200 with the whole content and the header fields of verified content, and no others. */
    public void assertVerified(final byte[] content) {
        this.assertVerified(content, Map.of());
    }

    /** The same for a response that has these {@code others} too. */
    void assertVerified(final byte[] content, final Map<String, String> others) {
        assertEquals("HTTP/1.1 200 OK", this.status());
        final var expected = verified(content, 0, content.length);
        expected.putAll(others);
        assertEquals(expected, this.headers());
        assertArrayEquals(content, this.bodyBytes());
    }

    /** Checks that this is a 206 with the bytes {@code from} to before {@code to} of the content. */
    public void assertPart(final byte[] content, final int from, final int to) {
        assertEquals("HTTP/1.1 206 Partial Content", this.status());
        assertEquals(verified(content, from, to), this.headers());
        assertArrayEquals(Arrays.copyOfRange(content, from, to), this.bodyBytes());
    }

    /**
     * Checks that this content, which was still arriving, is cut off, that its declared length was that of the whole,
     * and that nothing but content followed the head.
     */
    void assertCutOffWithin(final byte[] content) {
        this.assertCutOff();
        this.assertArriving(content, Map.of());
        this.assertBeginningOf(content);
    }

    /**
     * Checks that every client can tell that this content is not complete. That the connection was closed after it is
     * for the one who made the capture to see.
     */
    public void assertCutOff() {
        assertTrue(this.raw.startsWith("HTTP/1.1 200 "), "status");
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
        final var headers = ofContent(
                Map.of("content-length", Integer.toString(to - from), "accept-ranges", "bytes", "etag", tag(content)));
        if (to - from < content.length) {
            headers.put("content-range", "bytes %d-%d/%d".formatted(from, to - 1, content.length));
        }
        return headers;
    }
}
