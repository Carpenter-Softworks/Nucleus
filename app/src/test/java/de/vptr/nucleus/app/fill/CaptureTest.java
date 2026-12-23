package de.vptr.nucleus.app.fill;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Proves the check that the tests of refused content rely on. */
class CaptureTest {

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
}
