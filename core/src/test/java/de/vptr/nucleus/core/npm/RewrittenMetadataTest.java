package de.vptr.nucleus.core.npm;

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
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

class RewrittenMetadataTest {

    private static final String LINK = "https://npm.example.org/";

    @Test
    void replacesTheLinksOfScopedAndUnscopedPackages() throws IOException {
        final var document = """
                {"name":"@s/a","versions":{
                "1.0.0":{"name":"@s/a","dist":{"shasum":"ab","tarball":"https://registry/@s/a/-/a-1.0.0.tgz"}},
                "2.0.0":{"name":"a","dist":{"tarball":"https://registry/a/-/a-2.0.0.tgz","size":1}}}}""";
        assertEquals("""
                {"name":"@s/a","versions":{\
                "1.0.0":{"name":"@s/a","dist":{"shasum":"ab","tarball":"https://npm.example.org/1.0.0"}},\
                "2.0.0":{"name":"a","dist":{"tarball":"https://npm.example.org/2.0.0","size":1}}}}""",
                rewritten(document));
    }

    @Test
    void replacesEveryDuplicate() throws IOException {
        final var document = """
                {"versions":{"1":{"dist":{"tarball":"a","tarball":"b"},"dist":{"tarball":"c"}},
                "1":{"dist":{"tarball":"d"}}},"versions":{"2":{"dist":{"tarball":"e"}}}}""";
        final var one = "\"tarball\":\"" + LINK + "1\"";
        assertEquals(
                "{\"versions\":{\"1\":{\"dist\":{" + one + "," + one + "},\"dist\":{" + one + "}},\"1\":{\"dist\":{"
                        + one + "}}},\"versions\":{\"2\":{\"dist\":{\"tarball\":\"" + LINK + "2\"}}}}",
                rewritten(document));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"a\":[{\"tarball\":\"x\"}]}", "[[\"x\"],{}]", "42", "null", "true", "\"x\"" })
    void replacesLinkOfAnyType(final String value) throws IOException {
        assertEquals("{\"versions\":{\"1\":{\"dist\":{\"tarball\":\"" + LINK + "1\",\"after\":0}}}}",
                rewritten("{\"versions\":{\"1\":{\"dist\":{\"tarball\":" + value + ",\"after\":0}}}}"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"dist\":{\"tarball\":\"x\"}}", "{\"tarball\":\"x\"}",
            "{\"time\":{\"versions\":{\"1\":{\"dist\":{\"tarball\":\"x\"}}}}}",
            "{\"versions\":[{\"dist\":{\"tarball\":\"x\"}}]}", "{\"versions\":{\"1\":[{\"tarball\":\"x\"}]}}",
            "{\"versions\":{\"1\":{\"dist\":[{\"tarball\":\"x\"}]}}}",
            "{\"versions\":{\"1\":{\"dist\":{\"a\":{\"tarball\":\"x\"}}}}}",
            "{\"versions\":{\"1\":{\"dist\":{\"Tarball\":\"x\"}}}}",
            "{\"versions\":{\"1\":{\"other\":{\"tarball\":\"x\"}}}}",
            "{\"other\":{\"1\":{\"dist\":{\"tarball\":\"x\"}}}}", "{\"a\":[[{\"dist\":{\"tarball\":\"x\"}}]]}" })
    void leavesTheSameNamesElsewhere(final String document) throws IOException {
        assertEquals(document, rewritten(document));
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "[{}]", "\"a\"", "1", "", "  ", "[secret", "\"secret", "{}{}", "{} 1", "{}[]",
            "{}[secret", "{}\"secret" })
    void refusesAllButOneObject(final String document) {
        final var refusal = assertThrows(IOException.class, () -> rewritten(document));
        // Not a document that the parser refuses, so no security event.
        assertEquals(IOException.class, refusal.getClass(), refusal::toString);
        assertTrue(String.valueOf(refusal.getMessage()).contains("document"), refusal::toString);
    }

    @Test
    void passesWhiteSpaceAfterTheRoot() throws IOException {
        assertEquals("{}", rewritten("{} \r\n\t "));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{", "{\"a\":1", "{\"a\":\"b", "{\"versions\":{\"1\":{\"dist\":{\"tarball\":",
            "{\"versions\":{\"1\":{\"dist\":{\"tarball\":{\"a\":", "{} x" })
    void failsOnTruncatedDocument(final String document) {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> rewritten(document));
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
        try (var rewritten = new RewrittenMetadata(document, Long.MAX_VALUE, version -> LINK)) {
            assertSame(failure, assertThrows(IOException.class, rewritten::readAllBytes));
        }
    }

    @Test
    void passesOnRefusedVersion() throws IOException {
        final var refusal = new IOException("refused");
        try (var rewritten = new RewrittenMetadata(stream("{\"versions\":{\"x\":{\"dist\":{\"tarball\":0}}}}"),
                Long.MAX_VALUE, version -> {
                    assertEquals("x", version);
                    throw refusal;
                })) {
            assertSame(refusal, assertThrows(IOException.class, rewritten::readAllBytes));
        }
    }

    @Test
    void closingEarlyClosesTheDocumentAndReadsNoMore() throws IOException {
        final var document = new Counting(stream("{\"a\":[" + "0,".repeat(100_000) + "0]}"));
        final var rewritten = new RewrittenMetadata(document, Long.MAX_VALUE, version -> LINK);
        assertEquals('{', rewritten.read());
        final var read = document.read;
        rewritten.close();
        rewritten.close();
        assertEquals(1, document.closed);
        assertEquals(read, document.read);
        assertTrue(read < 100_000, () -> "read " + read);
    }

    @Test
    void readsByteByByteAsInBlocks() throws IOException {
        final var document =
                "{\"versions\":{\"1\":{\"dist\":{\"tarball\":\"x\"},\"é€𝄞\":[" + "\"é\",".repeat(5000) + "0]}}}";
        final var bytes = new ByteArrayOutputStream();
        try (var rewritten = rewriting(document)) {
            for (var next = rewritten.read(); next >= 0; next = rewritten.read()) {
                bytes.write(next);
            }
            assertEquals(-1, rewritten.read());
        }
        try (var rewritten = rewriting(document)) {
            assertArrayEquals(bytes.toByteArray(), rewritten.readNBytes(1 << 20));
            assertEquals(-1, rewritten.read(new byte[10], 0, 10));
        }
    }

    @Test
    void passesStringOfSeveralMegabytes() throws IOException {
        final var document = "{\"readme\":\"" + "a".repeat(3 << 20) + "\"}";
        assertEquals(document, rewritten(document));
    }

    @Test
    void keepsNumbersAndAnUnpairedSurrogate() throws IOException {
        final var numbers = "{\"n\":[1E400,-0,1.0,0.10,12345678901234567890123,1e-7,1.50E+3,-0.0]}";
        assertEquals(numbers, rewritten(numbers));
        final var surrogate = "{\"a\":\"\\ud800\"}";
        assertDoesNotThrow(() -> assertEquals(tokens(surrogate), tokens(rewritten(surrogate))));
    }

    /**
     * jackson-core 2.21.10 refuses such a name, and 2.21.7 passed it on. If a release passes it on again, check that
     * the name comes out unchanged before this test follows: two names must never become one.
     */
    @Test
    void refusesUnpairedSurrogateInName() {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> rewritten("{\"\\ud800\":1}"));
        assertEquals("JSON that is not well-formed", refusal.getMessage());
    }

    @Test
    void changesNoTokenButTheLinks() throws IOException {
        final var document = """
                { "_id": "a", "a": 1, "a": null, "b": [ true, false, {}, [], -1.5e2, "\\u0000\\n\\"\\/é𝄞" ],
                  "versions": { "1": { "dist": { "tarball": "old" } } } }
                """;
        assertEquals(tokens(document.replace("old", LINK + "1")), tokens(rewritten(document)));
    }

    @Test
    void givesOutAsManyBytesAsAllowedAndNoMore() throws IOException {
        // Long enough for several of the generator's blocks, so that only the last one passes the lower limit.
        final var document = "{\"a\":[" + "\"é\",".repeat(5000) + "0]}";
        final var size = document.getBytes(UTF_8).length;
        try (var rewritten = new RewrittenMetadata(stream(document), size, version -> LINK)) {
            assertEquals(document, new String(rewritten.readAllBytes(), UTF_8));
        }
        try (var rewritten = new RewrittenMetadata(stream(document), size - 1, version -> LINK)) {
            assertTrue(givenBeforeTooLarge(rewritten) < size);
        }
    }

    @Test
    void failsIfOnlyTheRewrittenDocumentIsLargerThanAllowed() throws IOException {
        final var document = "{\"versions\":{\"" + "1".repeat(100) + "\":{\"dist\":{\"tarball\":0,\"tarball\":0}}}}";
        final var limit = 2 * document.length();
        try (var rewritten = new RewrittenMetadata(stream(document), limit, version -> LINK + version)) {
            assertTrue(givenBeforeTooLarge(rewritten) <= limit);
        }
    }

    /** How many bytes the stream gives out before it fails as too large, which every later read does too. */
    private static long givenBeforeTooLarge(final InputStream rewritten) {
        final var given = new AtomicLong();
        final var buffer = new byte[100];
        final var failure = assertThrows(IOException.class, () -> {
            for (var count = rewritten.read(buffer); count >= 0; count = rewritten.read(buffer)) {
                given.addAndGet(count);
            }
        });
        assertEquals("The rewritten document is larger than allowed", failure.getMessage());
        assertThrows(IOException.class, () -> rewritten.read(buffer));
        return given.get();
    }

    private static RewrittenMetadata rewriting(final String document) throws IOException {
        return new RewrittenMetadata(stream(document), Long.MAX_VALUE, version -> LINK + version);
    }

    private static String rewritten(final String document) throws IOException {
        try (var rewritten = rewriting(document)) {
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
