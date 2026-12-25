package de.vptr.nucleus.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

class AnswerTest {

    private static final long LENGTH = 10;
    private static final String HEX = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final Optional<Digest> VERIFIED = Optional.of(new Digest(DigestAlgorithm.SHA256, HEX));
    private static final String TAG = "\"" + HEX + "\"";
    private static final Answer WHOLE =
            new Answer(200, 0, LENGTH, Map.of("Content-Length", "10", "ETag", TAG, "Accept-Ranges", "bytes"));
    private static final Answer NOT_MODIFIED = new Answer(304, 0, 0, Map.of("ETag", TAG));

    private static Answer get(final Map<String, String> request) {
        return answer(false, request, LENGTH, VERIFIED);
    }

    private static Answer answer(final boolean head, final Map<String, String> request, final long length,
            final Optional<Digest> sha256) {
        return Answer.to(head, name -> Optional.ofNullable(request.get(name)), length, sha256);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            bytes=0-3,                  0, 3
            bytes=4-4,                  4, 4
            bytes=0-9,                  0, 9
            bytes=3-,                   3, 9
            bytes=-4,                   6, 9
            bytes=-11,                  0, 9
            bytes=-999999999999999999,  0, 9
            bytes=8-10,                 8, 9
            bytes=8-999999999999999999, 8, 9
            BYTES=1-2,                  1, 2
            Bytes=1-2,                  1, 2
            """)
    void singleRangeOfVerifiedContent(final String range, final long first, final long last) {
        final var count = last - first + 1;
        assertEquals(
                new Answer(206, first, count,
                        Map.of("Content-Length", Long.toString(count), "Content-Range",
                                "bytes " + first + "-" + last + "/10", "ETag", TAG, "Accept-Ranges", "bytes")),
                get(Map.of("Range", range)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "bytes=10-", "bytes=10-20", "bytes=999999999999999999-", "bytes=-0" })
    void unsatisfiableRangeNamesTheLength(final String range) {
        assertEquals(new Answer(416, 0, 0, Map.of("Content-Range", "bytes */10")), get(Map.of("Range", range)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "bytes=0-1,3-4", "bytes=0-1, bytes=3-4", "bytes=5-4", "bytes=20-15", "bytes=-",
            "items=0-1", "bytes=1000000000000000000-", "bytes=0-1000000000000000000", "bytes=-1000000000000000000",
            "bytes=a-b", "bytes=+1-2", "bytes 0-1", "bytes=0", "0-1", "" })
    void rangeThatCannotBeUsedIsIgnored(final String range) {
        assertEquals(WHOLE, get(Map.of("Range", range)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "bytes=0-", "bytes=0-0", "bytes=-1", "bytes=-0" })
    void emptyContentIgnoresRanges(final String range) {
        assertEquals(new Answer(200, 0, 0, Map.of("Content-Length", "0", "ETag", TAG, "Accept-Ranges", "bytes")),
                answer(false, Map.of("Range", range), 0, VERIFIED));
    }

    @ParameterizedTest
    @MethodSource
    void unverifiedContentIsAlwaysSentWhole(final Map<String, String> request) {
        final var got = answer(false, request, LENGTH, Optional.empty());
        final var tag = got.headers().getOrDefault("ETag", "none");
        assertEquals(new Answer(200, 0, LENGTH, Map.of("Content-Length", "10", "ETag", tag)), got);
        assertEquals(new Answer(200, 0, 0, Map.of("Content-Length", "10")),
                answer(true, request, LENGTH, Optional.empty()));
    }

    @Test
    void tagOfUnverifiedContentMatchesNothingLater() {
        final var tag = answer(false, Map.of(), LENGTH, Optional.empty()).headers().getOrDefault("ETag", "none");
        assertEquals(WHOLE, get(Map.of("Range", "bytes=3-", "If-Range", tag)));
        assertEquals(WHOLE, get(Map.of("If-None-Match", tag)));
        final var again = answer(false, Map.of("Range", "bytes=3-", "If-Range", tag, "If-None-Match", tag), LENGTH,
                Optional.empty());
        assertEquals(LENGTH, again.count());
        assertNotEquals(tag, again.headers().get("ETag"));
    }

    static Stream<Arguments> unverifiedContentIsAlwaysSentWhole() {
        return Stream.of(arguments(Map.of()), arguments(Map.of("Range", "bytes=0-3")),
                arguments(Map.of("Range", "bytes=10-")), arguments(Map.of("Range", "bytes=0-1,3-4")),
                arguments(Map.of("Range", "junk")), arguments(Map.of("Range", "bytes=0-3", "If-Range", TAG)),
                arguments(Map.of("Range", "bytes=0-3", "If-Range", "junk")), arguments(Map.of("If-None-Match", TAG)),
                arguments(Map.of("If-None-Match", "*")));
    }

    @ParameterizedTest
    @ValueSource(strings = { TAG, "W/" + TAG, "\"other\", " + TAG, "\"other\",W/" + TAG + " , \"more\"", "*" })
    void matchingTagIsNotModified(final String ifNoneMatch) {
        assertEquals(NOT_MODIFIED, get(Map.of("If-None-Match", ifNoneMatch)));
        assertEquals(NOT_MODIFIED, answer(true, Map.of("If-None-Match", ifNoneMatch), LENGTH, VERIFIED));
        assertEquals(NOT_MODIFIED, get(Map.of("If-None-Match", ifNoneMatch, "If-Range", "junk", "Range", "bytes=0-3")));
        assertEquals(NOT_MODIFIED, get(Map.of("If-None-Match", ifNoneMatch, "Range", "bytes=10-")));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "\"other\"", HEX, "\"" + HEX, "w/" + TAG, "W/ " + TAG, "W/" + HEX, "\"other\", *" })
    void otherTagsAreNoMatch(final String ifNoneMatch) {
        assertEquals(WHOLE, get(Map.of("If-None-Match", ifNoneMatch)));
    }

    @Test
    void ifRangeNeedsExactlyTheTag() {
        final var part = new Answer(206, 0, 4,
                Map.of("Content-Length", "4", "Content-Range", "bytes 0-3/10", "ETag", TAG, "Accept-Ranges", "bytes"));
        assertEquals(part, get(Map.of("Range", "bytes=0-3", "If-Range", TAG)));
        Stream.of("W/" + TAG, HEX, "\"other\"", TAG + ", " + TAG, "*", "Fri, 25 Dec 2026 00:00:00 GMT", "junk", "")
                .forEach(ifRange -> {
                    assertEquals(WHOLE, get(Map.of("Range", "bytes=0-3", "If-Range", ifRange)), ifRange);
                    assertEquals(WHOLE, get(Map.of("Range", "bytes=10-", "If-Range", ifRange)), ifRange);
                });
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            If-Modified-Since;   Fri, 25 Dec 2026 00:00:00 GMT
            If-Unmodified-Since; Thu, 01 Jan 1970 00:00:00 GMT
            If-Match;            "other"
            """)
    void datesAndIfMatchAreIgnored(final String name, final String value) {
        assertEquals(WHOLE, get(Map.of(name, value)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "bytes=0-3", "bytes=10-" })
    void headIgnoresRanges(final String range) {
        assertEquals(new Answer(200, 0, 0, WHOLE.headers()),
                answer(true, Map.of("Range", range, "If-Range", TAG), LENGTH, VERIFIED));
    }
}
