package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.RefusedContentException;

class JsonObjectsTest {

    @Test
    void givesEveryMemberInOrderAndOnlyStringsAsStrings() throws IOException {
        assertEquals(
                List.of("a=Optional[b]", "n=Optional.empty", "o=Optional.empty", "l=Optional.empty", "a=Optional[]"),
                read("{\"a\":\"b\",\"n\":1,\"o\":{\"x\":\"y\"},\"l\":[\"s\"],\"a\":\"\"} \r\n",
                        JsonObjectsTest::members));
    }

    @Test
    void readsObjectsInAnArray() throws IOException {
        assertEquals(List.of("a=Optional[1]", "b=Optional[2]"),
                read("{\"f\":[{\"a\":\"1\"},{\"b\":\"2\"}]}", parser -> {
                    final var members = new ArrayList<String>();
                    assertEquals("f", JsonObjects.nextName(parser));
                    while (parser.nextToken() == JsonToken.START_OBJECT) {
                        members.addAll(members(parser));
                    }
                    assertNull(JsonObjects.nextName(parser));
                    return members;
                }));
    }

    @ParameterizedTest
    @ValueSource(
            strings = { "", "  ", "[]", "\"a\"", "[secret", "\"secret", "{}{}", "{} 1", "{}[secret", "{}\"secret" })
    void refusesAllButOneObject(final String document) {
        // Not a document that the parser refuses, so no security event.
        final var refusal = assertThrows(RefusedContentException.class, () -> read(document, JsonObjectsTest::members));
        assertEquals(RefusedContentException.class, refusal.getClass(), refusal::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = { "{} x", "{", "{\"a\":1", "{\"a\":{}", "{\"a\":[" })
    void namesWhatTheParserRefuses(final String document) {
        final var refusal =
                assertThrows(RefusedDocumentException.class, () -> read(document, JsonObjectsTest::members));
        assertEquals("JSON that is not well-formed", refusal.getMessage());
    }

    @Test
    void refusesReadingThatStopsBeforeTheEnd() {
        assertThrows(RefusedContentException.class, () -> read("{\"a\":1}", _ -> "early"));
    }

    @Test
    void closesTheDocument() throws IOException {
        final var whole = new CloseRecorder("{}".getBytes(UTF_8));
        JsonObjects.read(whole, JsonObjectsTest::members);
        assertEquals(1, whole.closed);
        final var broken = new CloseRecorder("[]".getBytes(UTF_8));
        assertThrows(RefusedContentException.class, () -> JsonObjects.read(broken, JsonObjectsTest::members));
        assertEquals(1, broken.closed);
    }

    @Test
    void passesOnTheExceptionOfTheDocument() {
        final var failure = new IOException("broken");
        final var document = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw failure;
            }
        };
        assertSame(failure,
                assertThrows(IOException.class, () -> JsonObjects.read(document, JsonObjectsTest::members)));
    }

    private static List<String> members(final JsonParser parser) throws IOException {
        final var members = new ArrayList<String>();
        for (var name = JsonObjects.nextName(parser); name != null; name = JsonObjects.nextName(parser)) {
            final Optional<String> value = JsonObjects.string(parser);
            members.add(name + "=" + value);
            parser.skipChildren();
        }
        return members;
    }

    private static <T> T read(final String document, final JsonObjects.Reading<T> reading) throws IOException {
        return JsonObjects.read(new ByteArrayInputStream(document.getBytes(UTF_8)), reading);
    }
}
