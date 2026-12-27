package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.quarkus.test.junit.QuarkusTest;

/** Over a raw socket, since an HTTP client would normalise the path. */
@QuarkusTest
class PathFilterTest extends LinkRequests {

    private static final String REFUSAL = "nucleus accepts only paths in plain form: no empty or dot segments, no "
            + "semicolon, no character that needs an escape, and at most 1000 characters.";

    @ParameterizedTest
    @ValueSource(strings = { "/x/../link", "/li%2Fnk", "/stored/a%2fb", "//link", "/./link", "/%2e/link", "/link;x",
            "/link%3Bx", "/link%00", "/link%C3%A9", "/link%252e", "/x/%2e%2e/link",
            "http://npm.example.org/x/../link" })
    void refusesUnclearPath(final String target) throws IOException {
        final var response = this.getTarget(target, ACCEPTED_HOST);
        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
        assertTrue(response.contains("\r\nContent-Type: text/plain\r\n"), response);
        assertTrue(response.endsWith("\r\n\r\n" + REFUSAL), response);
        assertFalse(response.contains(LINK), response);
    }

    @Test
    void neverRepeatsThePath() throws IOException {
        final var response = this.getTarget("/hunter2//x", ACCEPTED_HOST);
        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
        assertFalse(response.contains("hunter2"), response);
    }

    @ParameterizedTest
    @ValueSource(strings = { "/link", "/li%6Ek", "/link?q=%2F/../", "http://npm.example.org/link" })
    void passesPlainPath(final String target) throws IOException {
        final var response = this.getTarget(target, ACCEPTED_HOST);
        assertTrue(response.startsWith("HTTP/1.1 200 ") && response.endsWith("\r\n\r\n" + LINK), response);
    }

    @Test
    void refusesWrongHostFirst() throws IOException {
        final var response = this.getTarget("/x/../link", "Host: " + FORGED_NAME);
        assertTrue(response.startsWith("HTTP/1.1 421 "), response);
    }

    @ParameterizedTest
    @CsvSource({ "/stored/a, /stored/a", "/stored/a%41/, /stored/aA/", "/st%6Fred/%40s?q=1, /stored/@s",
            "/stored/@scope%2fname, /stored/@scope/name", "/stored/@scope%2Fname, /stored/@scope/name",
            "/stored/%40scope%2fname, /stored/@scope/name", "/stored/%40scope%2Fname, /stored/@scope/name" })
    void resourceGetsTheStoredPath(final String target, final String body) throws IOException {
        final var response = this.getTarget(target, ACCEPTED_HOST);
        assertTrue(response.startsWith("HTTP/1.1 200 ") && response.endsWith("\r\n\r\n" + body), response);
    }
}
