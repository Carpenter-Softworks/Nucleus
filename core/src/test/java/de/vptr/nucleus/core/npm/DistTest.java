package de.vptr.nucleus.core.npm;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.parse.RefusedDocumentException;

class DistTest {

    private static final String DIST = "{\"shasum\":\"s\",\"files\":[{}],\"tarball\":\"t\",\"integrity\":\"i\"}";
    private static final Optional<Dist> ALL =
            Optional.of(new Dist(Optional.of("t"), Optional.of("i"), Optional.of("s")));

    @Test
    void fromTheDocumentOfOneVersion() throws IOException {
        assertEquals(ALL, ofVersion("{\"name\":\"a\",\"version\":\"1\",\"x\":{\"dist\":0},\"dist\":" + DIST + "}"));
    }

    @Test
    void fromPackageDocument() throws IOException {
        assertEquals(ALL, ofPackage("{\"name\":\"a\",\"versions\":{\"0\":{\"dist\":{}},\"1\":{\"name\":{},\"dist\":"
                + DIST + "},\"2\":{}},\"time\":{}} \n"));
    }

    @Test
    void onlyStringsCount() throws IOException {
        final var none = Optional.of(new Dist(Optional.empty(), Optional.empty(), Optional.empty()));
        assertEquals(none, ofVersion(
                "{\"version\":\"1\",\"dist\":{\"tarball\":1,\"integrity\":{\"a\":\"b\"},\"shasum\":[\"a\"]}}"));
        assertEquals(none, ofVersion("{\"version\":\"1\",\"dist\":{}}"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"tarball\":\"old\",\"tarball\":\"t\",\"integrity\":null,\"integrity\":\"i\"",
            "\"tarball\":\"t\",\"integrity\":\"i\",\"shasum\":0" })
    void lastOfEqualNamesInDistWins(final String members) throws IOException {
        assertEquals(Optional.of("t"),
                ofVersion("{\"version\":\"1\",\"dist\":{" + members + "}}").flatMap(Dist::tarball));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"tarball\"", "\"integrity\"", "\"shasum\"" })
    void laterValueOfAnotherTypeRemovesTheString(final String name) throws IOException {
        assertEquals(Optional.of(new Dist(Optional.empty(), Optional.empty(), Optional.empty())),
                ofVersion("{\"version\":\"1\",\"dist\":{" + name + ":\"a\"," + name + ":{}}}"));
    }

    @Test
    void lastOfEqualNamesWinsInVersionDocument() throws IOException {
        assertEquals(ALL, ofVersion("{\"version\":\"0\",\"dist\":null,\"version\":\"1\",\"dist\":" + DIST + "}"));
        assertEquals(Optional.empty(), ofVersion("{\"version\":\"1\",\"dist\":{},\"version\":\"2\"}"));
        assertEquals(Optional.empty(), ofVersion("{\"version\":\"1\",\"dist\":{},\"version\":1}"));
        assertEquals(Optional.empty(), ofVersion("{\"version\":\"1\",\"dist\":{},\"dist\":null}"));
    }

    @Test
    void lastOfEqualNamesWinsInPackageDocument() throws IOException {
        final var version = "\"1\":{\"dist\":" + DIST + "}";
        assertEquals(ALL, ofPackage("{\"versions\":[],\"versions\":{\"1\":0," + version + "}}"));
        for (final var later : new String[] { "{\"versions\":{" + version + "},\"versions\":{}}",
                "{\"versions\":{" + version + "},\"versions\":null}", "{\"versions\":{" + version + ",\"1\":{}}}",
                "{\"versions\":{" + version + ",\"1\":[]}}", "{\"versions\":{\"1\":{\"dist\":{},\"dist\":\"a\"}}}" }) {
            assertEquals(Optional.empty(), ofPackage(later), later);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = { "{}", "{\"version\":\"2\",\"dist\":{}}", "{\"version\":1,\"dist\":{}}", "{\"version\":\"1\"}",
                    "{\"version\":\"1\",\"dist\":[{}]}", "{\"dist\":{}}", "{\"x\":{\"version\":\"1\",\"dist\":{}}}" })
    void noDocumentOfThisVersion(final String document) throws IOException {
        assertEquals(Optional.empty(), ofVersion(document));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{}", "{\"versions\":{}}", "{\"versions\":{\"2\":{\"dist\":{}}}}",
            "{\"versions\":[{\"dist\":{}}]}", "{\"versions\":\"1\"}", "{\"versions\":{\"1\":{}}}",
            "{\"x\":{\"versions\":{\"1\":{\"dist\":{}}}}}" })
    void versionNotInThePackageDocument(final String document) throws IOException {
        assertEquals(Optional.empty(), ofPackage(document));
    }

    @ParameterizedTest
    @ValueSource(
            strings = { "", "  ", "[]", "\"a\"", "[secret", "\"secret", "{}{}", "{} 1", "{}[secret", "{}\"secret" })
    void refusesAllButOneObject(final String document) {
        for (final Executable reading : List.<Executable>of(() -> ofVersion(document), () -> ofPackage(document))) {
            // npm's own refusal, of which the parser knows nothing: no document that it refuses, so no security event.
            final var refusal = assertThrows(IOException.class, reading);
            assertEquals(IOException.class, refusal.getClass(), refusal::toString);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = { "{} x", "{", "{\"version\":\"1\",\"dist\":{}", "{\"versions\":{\"1\":{\"dist\":{", "{\"a\":[" })
    void namesWhatTheParserRefuses(final String document) {
        for (final Executable reading : List.<Executable>of(() -> ofVersion(document), () -> ofPackage(document))) {
            final var refusal = assertThrows(RefusedDocumentException.class, reading);
            assertEquals("JSON that is not well-formed", refusal.getMessage());
        }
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
        assertSame(failure, assertThrows(IOException.class, () -> Dist.ofVersion(document, "1")));
        assertSame(failure, assertThrows(IOException.class, () -> Dist.ofPackage(document, "1")));
    }

    private static Optional<Dist> ofVersion(final String document) throws IOException {
        return Dist.ofVersion(new ByteArrayInputStream(document.getBytes(UTF_8)), "1");
    }

    private static Optional<Dist> ofPackage(final String document) throws IOException {
        return Dist.ofPackage(new ByteArrayInputStream(document.getBytes(UTF_8)), "1");
    }
}
