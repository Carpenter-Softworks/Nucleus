package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.RefusedContentException;

class RewrittenJsonTest {

    private static final RewrittenJson.Edit NOTHING = (_, _) -> false;

    /** Leaves out every member {@code out}, with its value. */
    private static final RewrittenJson.Edit LEAVE_OUT = (parser, _) -> {
        if (parser.currentToken() != JsonToken.FIELD_NAME || !"out".equals(parser.currentName())) {
            return false;
        }
        parser.nextToken();
        parser.skipChildren();
        return true;
    };

    /** Adds two members at the end of every object. */
    private static final RewrittenJson.Edit ADD = (parser, generator) -> {
        if (parser.currentToken() == JsonToken.END_OBJECT) {
            generator.writeStringField("added", "x");
            generator.writeBooleanField("more", false);
        }
        return false;
    };

    @Test
    void leavesOutWhatTheEditDealsWith() throws IOException {
        assertEquals("{\"a\":[{\"b\":1},{}],\"c\":\"out\"}", rewritten(
                "{\"out\":{\"x\":[1,{}]},\"a\":[{\"out\":[[]],\"b\":1},{\"out\":0}],\"c\":\"out\"}", LEAVE_OUT));
    }

    @Test
    void writesWhatTheEditAddsBeforeTheClosingBrace() throws IOException {
        final var added = "\"added\":\"x\",\"more\":false}";
        assertEquals("{\"a\":[{" + added + ",{\"b\":1," + added + "]," + added,
                rewritten("{\"a\":[{},{\"b\":1}]}", ADD));
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "[{}]", "\"a\"", "1", "", "  ", "[secret", "\"secret", "{}{}", "{} 1", "{}[]",
            "{}[secret", "{}\"secret" })
    void refusesAllButOneObject(final String document) {
        final var refusal = assertThrows(RefusedContentException.class, () -> rewritten(document, NOTHING));
        // Not a document that the parser refuses, so no security event.
        assertEquals(RefusedContentException.class, refusal.getClass(), refusal::toString);
        assertTrue(String.valueOf(refusal.getMessage()).contains("document"), refusal::toString);
    }

    @Test
    void passesWhiteSpaceAfterTheRoot() throws IOException {
        assertEquals("{}", rewritten("{} \r\n\t ", NOTHING));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{", "{\"a\":1", "{\"a\":\"b", "{\"a\":[", "{\"out\":{\"a\":", "{} x" })
    void failsOnTruncatedDocument(final String document) {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> rewritten(document, LEAVE_OUT));
        assertEquals("JSON that is not well-formed", refusal.getMessage());
    }

    @Test
    void passesOnTheExceptionOfTheDocument() throws IOException {
        final var failure = new IOException("broken") {
            private static final long serialVersionUID = 1L;
        };
        final var broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw failure;
            }
        };
        final var document = new SequenceInputStream(stream("{\"a\":\"b\","), broken);
        try (var rewritten = new RewrittenJson(document, Long.MAX_VALUE, NOTHING)) {
            assertSame(failure, assertThrows(IOException.class, rewritten::readAllBytes));
        }
    }

    @Test
    void passesOnTheExceptionOfTheEdit() throws IOException {
        final var refusal = new IOException("refused");
        try (var rewritten = new RewrittenJson(stream("{}"), Long.MAX_VALUE, (_, _) -> {
            throw refusal;
        })) {
            assertSame(refusal, assertThrows(IOException.class, rewritten::readAllBytes));
        }
    }

    @Test
    void failsEveryReadAfterOneThatFailed() throws IOException {
        final var refusals = new AtomicInteger();
        final RewrittenJson.Edit once = (_, _) -> {
            if (refusals.getAndIncrement() == 0) {
                throw new IOException("refused");
            }
            return false;
        };
        try (var rewritten = new RewrittenJson(stream("{\"files\":[1]}"), Long.MAX_VALUE, once)) {
            assertThrows(IOException.class, rewritten::readAllBytes);
            final var again = assertThrows(IOException.class, rewritten::readAllBytes);
            assertEquals("The stream failed or was closed before", again.getMessage());
        }
    }

    @Test
    void closingEarlyClosesTheDocumentAndReadsNoMore() throws IOException {
        final var document = new Counting(stream("{\"a\":[" + "0,".repeat(100_000) + "0]}"));
        final var rewritten = new RewrittenJson(document, Long.MAX_VALUE, NOTHING);
        assertEquals('{', rewritten.read());
        final var read = document.read;
        rewritten.close();
        rewritten.close();
        // Not even what was written already.
        assertThrows(IOException.class, rewritten::read);
        assertEquals(1, document.closed);
        assertEquals(read, document.read);
        assertTrue(read < 100_000, () -> "read " + read);
    }

    @Test
    void answersReadOfNoBytesWithoutCopyingOn() throws IOException {
        final var copied = new AtomicInteger();
        final RewrittenJson.Edit counting = (_, _) -> {
            copied.incrementAndGet();
            return false;
        };
        final var document = "{\"a\":[" + "0,".repeat(10_000) + "0]}";
        try (var rewritten = new RewrittenJson(stream(document), Long.MAX_VALUE, counting)) {
            // All of the first part, so that the next byte takes another token.
            assertTrue(rewritten.read(new byte[document.length()]) < document.length());
            final var before = copied.get();
            assertEquals(0, rewritten.read(new byte[0]));
            assertEquals(before, copied.get());
        }
    }

    @Test
    void readsByteByByteAsInBlocks() throws IOException {
        final var document = "{\"é€𝄞\":[" + "\"é\",".repeat(5000) + "0]}";
        final var bytes = new ByteArrayOutputStream();
        try (var rewritten = new RewrittenJson(stream(document), Long.MAX_VALUE, NOTHING)) {
            for (var next = rewritten.read(); next >= 0; next = rewritten.read()) {
                bytes.write(next);
            }
            assertEquals(-1, rewritten.read());
        }
        try (var rewritten = new RewrittenJson(stream(document), Long.MAX_VALUE, NOTHING)) {
            assertArrayEquals(bytes.toByteArray(), rewritten.readNBytes(1 << 20));
            assertEquals(-1, rewritten.read(new byte[10], 0, 10));
        }
    }

    @Test
    void passesStringOfSeveralMegabytes() throws IOException {
        final var document = "{\"readme\":\"" + "a".repeat(3 << 20) + "\"}";
        assertEquals(document, rewritten(document, NOTHING));
    }

    @Test
    void keepsNumbersAndAnUnpairedSurrogate() throws IOException {
        final var numbers = "{\"n\":[1E400,-0,1.0,0.10,12345678901234567890123,1e-7,1.50E+3,-0.0]}";
        assertEquals(numbers, rewritten(numbers, NOTHING));
        final var surrogate = "{\"a\":\"\\ud800\"}";
        assertDoesNotThrow(() -> assertEquals(tokens(surrogate), tokens(rewritten(surrogate, NOTHING))));
    }

    /**
     * jackson-core 2.21.10 refuses such a name, and 2.21.7 passed it on. If a release passes it on again, check that
     * the name comes out unchanged before this test follows: two names must never become one.
     */
    @Test
    void refusesUnpairedSurrogateInName() {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> rewritten("{\"\\ud800\":1}", NOTHING));
        assertEquals("JSON that is not well-formed", refusal.getMessage());
    }

    @Test
    void changesNoTokenOfItsOwn() throws IOException {
        final var document = """
                { "_id": "a", "a": 1, "a": null, "b": [ true, false, {}, [], -1.5e2, "\\u0000\\n\\"\\/é𝄞" ] }
                """;
        assertEquals(tokens(document), tokens(rewritten(document, NOTHING)));
    }

    @Test
    void givesOutAsManyBytesAsAllowedAndNoMore() throws IOException {
        // Long enough for several of the generator's blocks, so that only the last one passes the lower limit.
        final var document = "{\"a\":[" + "\"é\",".repeat(5000) + "0]}";
        final var size = document.getBytes(UTF_8).length;
        try (var rewritten = new RewrittenJson(stream(document), size, NOTHING)) {
            assertEquals(document, new String(rewritten.readAllBytes(), UTF_8));
        }
        try (var rewritten = new RewrittenJson(stream(document), size - 1, NOTHING)) {
            assertTrue(givenBeforeTooLarge(rewritten) < size);
        }
    }

    @Test
    void countsWhatTheEditWrites() throws IOException {
        final var document = "{\"a\":[" + "{},".repeat(100) + "{}]}";
        final var limit = 2L * document.length();
        try (var rewritten = new RewrittenJson(stream(document), limit, ADD)) {
            assertTrue(givenBeforeTooLarge(rewritten) <= limit);
        }
    }

    /** How many bytes the stream gives out before it fails as too large, which every later read does too. */
    private static long givenBeforeTooLarge(final InputStream rewritten) {
        final var given = new AtomicLong();
        final var buffer = new byte[100];
        final var failure = assertThrows(RefusedContentException.class, () -> {
            for (var count = rewritten.read(buffer); count >= 0; count = rewritten.read(buffer)) {
                given.addAndGet(count);
            }
        });
        assertEquals("The rewritten document is larger than allowed", failure.getMessage());
        assertThrows(IOException.class, () -> rewritten.read(buffer));
        return given.get();
    }

    private static String rewritten(final String document, final RewrittenJson.Edit edit) throws IOException {
        try (var rewritten = new RewrittenJson(stream(document), Long.MAX_VALUE, edit)) {
            return new String(rewritten.readAllBytes(), UTF_8);
        }
    }

    private static InputStream stream(final String content) {
        return new ByteArrayInputStream(content.getBytes(UTF_8));
    }

    /** Each token with its text. */
    private static List<String> tokens(final String document) throws IOException {
        final var tokens = new ArrayList<String>();
        try (var parser = Parsers.json(stream(document))) {
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                tokens.add(token + " " + parser.getText());
            }
        }
        return tokens;
    }

    private static final class Counting extends FilterInputStream {

        private long read;
        private int closed;

        private Counting(final InputStream content) {
            super(content);
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            final var count = super.read(buffer, offset, length);
            this.read += Math.max(count, 0);
            return count;
        }

        @Override
        public void close() throws IOException {
            this.closed++;
            super.close();
        }
    }
}
