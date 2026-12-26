package de.vptr.nucleus.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RequestPathTest {

    @ParameterizedTest
    @ValueSource(strings = { "/", "/a", "/a/", "/a/b.jar", "/a+b", "/...", "/.a", "/a.", "/..a/b", "/@scope/a",
            "/A-Z_a~z0.9!$&'()*+,=:@" })
    void keepsPlainPath(final String path) {
        assertEquals(Optional.of(path), RequestPath.canonical(path));
    }

    @ParameterizedTest
    @CsvSource({ "/%41, /A", "/a%2Bb, /a+b", "/li%6Ek, /link", "/li%6ek, /link", "/%40s/a, /@s/a", "/a%24b, /a$b",
            "%2Fa, ", "/%2E, " })
    void decodesEscapesOnce(final String path, final String canonical) {
        assertEquals(Optional.ofNullable(canonical), RequestPath.canonical(path));
    }

    @ParameterizedTest
    @CsvSource({ "/@scope%2fname, /@scope/name", "/@scope%2Fname, /@scope/name", "/%40scope%2fname, /@scope/name",
            "/%40scope%2Fname, /@scope/name", "/npm/@scope%2fname/-/name-1.0.0.tgz, /npm/@scope/name/-/name-1.0.0.tgz",
            "/@a%2fb/@c%2fd, /@a/b/@c/d", "/@scope%2f, /@scope/" })
    void takesEscapedScopeSlash(final String path, final String canonical) {
        assertEquals(Optional.of(canonical), RequestPath.canonical(path));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "a", "a/b", "*", "//", "//a", "/a//b", "/a//", "/.", "/..", "/./a", "/a/.", "/a/..",
            "/a/../b", "/%2e%2e/a", "/%2E./a", "/a%2Fb", "/a%2fb", "%2F", "/%252e", "/%2541", "/a%20b", "/a b",
            "/a%00b", "/a%0Ab", "/a\n", "/a/..\n", "/a%C3%A9", "/a%80", "/a%FF", "/aé", "/a;x", "/a%3Bx", "/a\\b",
            "/a%5Cb", "/a#f", "/a%23f", "/a?q", "/a%3Fq", "/a%", "/a%4", "/a%zz", "/a%4z", "/a%z4", "/%%41", "/a\"b",
            "/a<b", "/a[b", "/x@scope%2fname", "/@scope%2fname%2fmore", "/@scope%252fname", "/@sc%6Fpe%2fname",
            "/@scope%2f%2fname", "/@scope%2f/name", "/@scope%2f..", "/@scope%2f.", "/@scope%2f../x" })
    void refusesEveryOtherSpelling(final String path) {
        assertEquals(Optional.empty(), RequestPath.canonical(path));
    }

    @Test
    void takesAtMostThousandCharactersAfterDecoding() {
        final var longest = "/" + "a".repeat(999);
        assertEquals(Optional.of(longest), RequestPath.canonical(longest));
        assertEquals(Optional.of(longest), RequestPath.canonical("/" + "%61".repeat(999)));
        assertEquals(Optional.empty(), RequestPath.canonical(longest + "a"));
    }

    /** The most segments that fit, and far more than fit. */
    @Test
    void takesManySegments() {
        final var most = "/a".repeat(500);
        assertEquals(Optional.of(most), RequestPath.canonical(most));
        assertEquals(Optional.empty(), RequestPath.canonical("/a".repeat(100_000)));
    }
}
