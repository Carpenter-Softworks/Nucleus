package de.vptr.nucleus.app.fill;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Proves the checks that the tests of what is on the wire rely on. */
class CaptureTest {

    private static final byte[] HELLO = "hello".getBytes(StandardCharsets.US_ASCII);
    private static final String GUARDS = """
            X-Content-Type-Options: nosniff\r
            Content-Security-Policy: default-src 'none'; sandbox\r
            Content-Disposition: attachment\r
            Cross-Origin-Resource-Policy: same-origin\r
            """;
    private static final String OK = "HTTP/1.1 200 OK\r\n" + GUARDS;
    private static final String PARTIAL = "HTTP/1.1 206 Partial Content\r\n" + GUARDS;
    private static final String VALIDATOR =
            "Accept-Ranges: bytes\r\nETag: \"2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824\"\r\n";
    private static final String NO_STORE = "Cache-Control: no-store\r\n";
    private static final String ARRIVING = NO_STORE + "ETag: \"arriving-01234567-89ab-cdef-0123-456789abcdef\"\r\n";
    private static final String PART = "Content-Range: bytes 1-3/5\r\n" + VALIDATOR + "Content-Length: 3\r\n\r\n";

    @Test
    void contentWithoutItsEndIsCutOff() {
        assertDoesNotThrow(new Capture("HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nhello")::assertCutOff);
    }

    /** The first is complete, the second chunked; each of the others breaks one rule only. */
    @ParameterizedTest
    @ValueSource(strings = { "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 99\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhel",
            "HTTP/1.1 200 OK\r\nContent-Length: 99\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 99\r\ncontent-length: 99\r\n\r\nhello", "HTTP/1.1 200 OK\r\n\r\nhello",
            "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 6\r\n\r\nhello" })
    void anythingElseIsNot(final String raw) {
        assertThrows(AssertionError.class, new Capture(raw)::assertCutOff);
    }

    @Test
    void arrivingContentWithoutItsEndIsCutOff() {
        assertDoesNotThrow(() -> new Capture(OK + ARRIVING + "Content-Length: 5\r\n\r\nhel").assertCutOffWithin(HELLO));
    }

    /** Other bytes, another length, no tag, the tag of verified content, and a further field. */
    @ParameterizedTest
    @ValueSource(
            strings = { OK + ARRIVING + "Content-Length: 5\r\n\r\nhex", OK + ARRIVING + "Content-Length: 6\r\n\r\nhel",
                    OK + NO_STORE + "Content-Length: 5\r\n\r\nhel", OK + VALIDATOR + "Content-Length: 5\r\n\r\nhel",
                    OK + ARRIVING + "Accept-Ranges: bytes\r\nContent-Length: 5\r\n\r\nhel" })
    void anythingElseIsNotArrivingContentCutOff(final String raw) {
        assertThrows(AssertionError.class, () -> new Capture(raw).assertCutOffWithin(HELLO));
    }

    @Test
    void wholeContentIsComplete() {
        assertDoesNotThrow(() -> new Capture(OK + ARRIVING + "Content-Length: 5\r\n\r\nhello").assertComplete(HELLO));
        assertDoesNotThrow(() -> new Capture(OK + VALIDATOR + "Content-Length: 5\r\n\r\nhello").assertComplete(HELLO));
    }

    @Test
    void verifiedContentNeedsItsValidator() {
        assertDoesNotThrow(() -> new Capture(OK + VALIDATOR + "Content-Length: 5\r\n\r\nhello").assertVerified(HELLO));
        assertThrows(AssertionError.class,
                () -> new Capture(OK + ARRIVING + "Content-Length: 5\r\n\r\nhello").assertVerified(HELLO));
    }

    /** Status, body, a further field, a doubled field, no tag, half a validator, and the tag of something else. */
    @ParameterizedTest
    @ValueSource(strings = { PARTIAL + ARRIVING + "Content-Length: 5\r\n\r\nhello",
            OK + ARRIVING + "Content-Length: 5\r\n\r\nhellO",
            OK + ARRIVING + "Content-Length: 5\r\nContent-Type: a/b\r\n\r\nhello",
            OK + ARRIVING + "Content-Length: 5\r\ncontent-length: 5\r\n\r\nhello",
            OK + NO_STORE + "Content-Length: 5\r\n\r\nhello",
            OK + "Accept-Ranges: bytes\r\nContent-Length: 5\r\n\r\nhello",
            OK + "Accept-Ranges: bytes\r\nETag: \"a\"\r\nContent-Length: 5\r\n\r\nhello" })
    void anythingElseIsNotComplete(final String raw) {
        assertThrows(AssertionError.class, () -> new Capture(raw).assertComplete(HELLO));
    }

    @Test
    void partIsRecognized() {
        assertDoesNotThrow(() -> new Capture(PARTIAL + PART + "ell").assertPart(HELLO, 1, 4));
    }

    /** Status, body, and no Content-Range. */
    @ParameterizedTest
    @ValueSource(strings = { OK + PART + "ell", PARTIAL + PART + "hel",
            PARTIAL + VALIDATOR + "Content-Length: 3\r\n\r\nell" })
    void anythingElseIsNotThePart(final String raw) {
        assertThrows(AssertionError.class, () -> new Capture(raw).assertPart(HELLO, 1, 4));
    }

    @Test
    void storedContentWithoutItsEndIsCutOff() {
        assertDoesNotThrow(() -> new Capture(PARTIAL + PART + "el").assertStoredCutOff(HELLO, 1, 4));
        assertDoesNotThrow(
                () -> new Capture(OK + VALIDATOR + "Content-Length: 5\r\n\r\nhel").assertStoredCutOff(HELLO, 0, 5));
    }

    /** Status, complete, other bytes, and no validator. */
    @ParameterizedTest
    @ValueSource(strings = { OK + PART + "el", PARTIAL + PART + "ell", PARTIAL + PART + "ll",
            PARTIAL + "Content-Range: bytes 1-3/5\r\nContent-Length: 3\r\n\r\nel" })
    void anythingElseIsNotStoredContentCutOff(final String raw) {
        assertThrows(AssertionError.class, () -> new Capture(raw).assertStoredCutOff(HELLO, 1, 4));
    }
}
