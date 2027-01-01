package de.vptr.nucleus.core.parse;

import static de.vptr.nucleus.core.parse.ParsersTest.failing;
import static de.vptr.nucleus.core.parse.ParsersTest.stream;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.RefusedContentException;

class InspectedJsonTest {

    private static final String FAILED_BEFORE = "The stream failed or was closed before";
    private static final String BAD = "A member \"bad\"";
    private static final int HEAD = InspectedJson.HEAD;

    /** The names that the inspection was shown. */
    private final List<String> names = new ArrayList<>();

    /** Refuses a member {@code bad} at any depth. */
    private final InspectedJson.Inspection inspection = parser -> {
        if (parser.currentToken() == JsonToken.FIELD_NAME) {
            this.names.add(parser.currentName());
            if ("bad".equals(parser.currentName())) {
                throw new RefusedContentException(BAD);
            }
        }
    };

    private InspectedJson inspected(final InputStream content) {
        return new InspectedJson(content, this.inspection);
    }

    /** What comes out for the content, which is read in pieces of the given size from a source that gives as few. */
    private byte[] passed(final byte[] content, final int piece) throws IOException {
        final var out = new ByteArrayOutputStream();
        try (var inspected = this.inspected(new Trickle(content, piece))) {
            final var buffer = new byte[piece];
            for (var count = inspected.read(buffer); count >= 0; count = inspected.read(buffer)) {
                out.write(buffer, 0, count);
            }
            assertEquals(-1, inspected.read());
        }
        return out.toByteArray();
    }

    private void assertPassed(final byte[] content) throws IOException {
        for (final var piece : new int[] { 7, 1000, HEAD, 3 * HEAD }) {
            this.names.clear();
            assertArrayEquals(content, this.passed(content, piece), () -> "in pieces of " + piece);
        }
    }

    private RefusedContentException refusal(final byte[] content) {
        final var inspected = this.inspected(new ByteArrayInputStream(content));
        final var refusal = assertThrows(RefusedContentException.class, inspected::readAllBytes);
        final var later = assertThrows(IOException.class, inspected::read);
        assertEquals(FAILED_BEFORE, later.getMessage());
        return refusal;
    }

    private static Stream<String> notJson() {
        return Stream.of("\37\213\b\0\377\376" + "x".repeat(2 * HEAD), "{{ .Template }}", "{\\rtf1 text}", "[1]",
                "[{\"bad\":1}]", "x{\"bad\":1}", "{'bad':1}", "\357\273\277{\"bad\":1}", "\13{\"bad\":1}",
                "{x" + "\377".repeat(HEAD), " ".repeat(HEAD - 2) + "{x\"bad\":1}");
    }

    @ParameterizedTest
    @MethodSource("notJson")
    void passesOnWhatDoesNotBeginAsAnObject(final String content) throws IOException {
        this.assertPassed(content.getBytes(ISO_8859_1));

        assertEquals(List.of(), this.names);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 100, HEAD - 1, HEAD, HEAD + 1, 5 * HEAD })
    void passesOnWhiteSpaceAlone(final int length) throws IOException {
        this.assertPassed(" \t\r\n".repeat(length).substring(0, length).getBytes(UTF_8));

        assertEquals(List.of(), this.names);
    }

    /** An object of the given length, whose last member has the given name. */
    private static byte[] object(final int length, final String name) {
        final var end = "\",\"" + name + "\":1}";
        return ("{\"a\":\"" + "x".repeat(length - 6 - end.length()) + end).getBytes(UTF_8);
    }

    @ParameterizedTest
    @ValueSource(ints = { 20, HEAD - 1, HEAD, HEAD + 1, 300_000 })
    void passesOnObjectThatWasInspectedToItsEnd(final int length) throws IOException {
        final var content = object(length, "z");
        assertEquals(length, content.length);

        this.assertPassed(content);

        assertEquals(List.of("a", "z"), this.names);
    }

    @ParameterizedTest
    @ValueSource(ints = { 20, HEAD - 1, HEAD, HEAD + 1, 300_000 })
    void refusesWhereverTheMemberStands(final int length) {
        assertEquals(BAD, this.refusal(object(length, "bad")).getMessage());
        final var first = "{\"bad\":\"" + "x".repeat(length) + "\"}";
        assertEquals(BAD, this.refusal(first.getBytes(UTF_8)).getMessage());
    }

    /** The head ends in the white space before the object, right before its brace or between it and the first name. */
    @ParameterizedTest
    @ValueSource(ints = { HEAD - 2, HEAD - 1, HEAD, HEAD + 1, 2 << 20 })
    void inspectsObjectAfterMuchWhiteSpace(final int space) throws IOException {
        this.assertPassed((" ".repeat(space) + "{\"a\":1}\n").getBytes(UTF_8));
        assertEquals(List.of("a"), this.names);

        assertEquals(BAD, this.refusal((" ".repeat(space) + "{\"bad\":1}").getBytes(UTF_8)).getMessage());
        assertEquals(BAD, this.refusal(("{" + " ".repeat(space) + "\"bad\":1}").getBytes(UTF_8)).getMessage());
    }

    /** Invalid UTF-8 anywhere in the parser's first block fails it before its first token. */
    @ParameterizedTest
    @ValueSource(strings = { "{\"a\":\"\377\",\"bad\":1}", "{\"bad\":\"\377\"}", "{}\377", "{\"a\":1", "{", "{ \"a\" x",
            "{\"a\":01}", "{}}\377" })
    void refusesWhatTheParserCannotRead(final String content) {
        final var refusal = this.refusal(content.getBytes(ISO_8859_1));

        assertEquals(RefusedDocumentException.class, refusal.getClass(), refusal::toString);
    }

    @Test
    void refusesDeepNesting() throws IOException {
        this.assertPassed(("{\"a\":" + "[".repeat(99) + "]".repeat(99) + "}").getBytes(UTF_8));

        final var refusal = this.refusal(("{\"a\":" + "[".repeat(100) + "]".repeat(100) + "}").getBytes(UTF_8));
        assertEquals("Objects and arrays nested deeper than the 100 allowed", refusal.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"a\":1}{\"bad\":1}", "{\"a\":1} x", "{\"a\":1}]" })
    void doesNotLookPastTheObject(final String content) throws IOException {
        this.assertPassed(content.getBytes(UTF_8));

        assertEquals(List.of("a"), this.names);
    }

    @Test
    void passesOnMuchThatFollowsTheObject() throws IOException {
        // Far enough behind it that the parser has not taken it with the block that holds the object's end.
        final var rest = " ".repeat(2 * HEAD) + "{\"bad\":\"\377\"}".repeat(HEAD);
        this.assertPassed(("{\"a\":1}" + rest).getBytes(ISO_8859_1));

        assertEquals(List.of("a"), this.names);
    }

    @Test
    void letsTheInspectionReadTheValueOfName() throws IOException {
        final var values = new ArrayList<String>();
        try (var inspected = new InspectedJson(stream("{\"a\":\"one\",\"b\":\"two\"}"), parser -> {
            if (parser.currentToken() == JsonToken.FIELD_NAME) {
                values.add(parser.nextTextValue());
            }
        })) {
            assertEquals("{\"a\":\"one\",\"b\":\"two\"}", new String(inspected.readAllBytes(), UTF_8));
        }
        assertEquals(List.of("one", "two"), values);
    }

    /** Before the head is read, while the content is parsed, and after that. */
    @ParameterizedTest
    @ValueSource(strings = { "", "{\"a\":\"", "{}", "text" })
    void leavesExceptionOfTheContentAsItIs(final String start) {
        final var failure = new IOException("cut off");
        final var content = start.isEmpty() ? failing(failure)
                : new SequenceInputStream(stream(start + " ".repeat(HEAD)), failing(failure));
        final var inspected = this.inspected(content);

        assertSame(failure, assertThrows(IOException.class, inspected::readAllBytes));
        assertEquals(FAILED_BEFORE, assertThrows(IOException.class, inspected::read).getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"a\":1}", "text" })
    void closesTheContentWithoutReadingTheRest(final String start) throws IOException {
        final var unread = new CloseRecorder((start + " ".repeat(3 * HEAD)).getBytes(UTF_8));
        final var all = unread.available();
        final var inspected = this.inspected(unread);
        assertDoesNotThrow(inspected::close);
        assertDoesNotThrow(inspected::close);
        assertEquals(all, unread.available());
        assertEquals(2, unread.closed);
        assertEquals(FAILED_BEFORE, assertThrows(IOException.class, inspected::read).getMessage());

        final var begun = new CloseRecorder((start + " ".repeat(3 * HEAD)).getBytes(UTF_8));
        try (var reading = this.inspected(begun)) {
            assertEquals('{' == start.charAt(0) ? '{' : 't', reading.read());
        }
        assertEquals(all - HEAD, begun.available());
        assertEquals(1, begun.closed);
    }

    /** Gives at most so many bytes at a time. */
    private static final class Trickle extends FilterInputStream {

        private final int most;

        private Trickle(final byte[] content, final int most) {
            super(new ByteArrayInputStream(content));
            this.most = most;
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            return super.read(buffer, offset, Math.min(length, this.most));
        }
    }
}
