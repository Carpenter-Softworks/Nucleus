package de.vptr.nucleus.core.npm;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.parse.RewrittenJson;

class TarballLinksTest {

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
    @ValueSource(strings = { "{\"versions\":{\"1\":{\"dist\":{\"tarball\":",
            "{\"versions\":{\"1\":{\"dist\":{\"tarball\":{\"a\":" })
    void failsOnDocumentTruncatedInLink(final String document) {
        final var refusal = assertThrows(RefusedDocumentException.class, () -> rewritten(document));
        assertEquals("JSON that is not well-formed", refusal.getMessage());
    }

    @Test
    void passesOnRefusedVersion() throws IOException {
        final var refusal = new IOException("refused");
        try (var rewritten = rewriting("{\"versions\":{\"x\":{\"dist\":{\"tarball\":0}}}}", Long.MAX_VALUE, version -> {
            assertEquals("x", version);
            throw refusal;
        })) {
            assertSame(refusal, assertThrows(IOException.class, rewritten::readAllBytes));
        }
    }

    @Test
    void failsIfOnlyTheRewrittenDocumentIsLargerThanAllowed() throws IOException {
        final var document = "{\"versions\":{\"" + "1".repeat(100) + "\":{\"dist\":{\"tarball\":0,\"tarball\":0}}}}";
        try (var rewritten = rewriting(document, 2L * document.length(), version -> LINK + version)) {
            final var failure = assertThrows(RefusedContentException.class, rewritten::readAllBytes);
            assertEquals("The rewritten document is larger than allowed", failure.getMessage());
        }
    }

    private static RewrittenJson rewriting(final String document, final long maxBytes, final TarballLinks.Links links)
            throws IOException {
        return new RewrittenJson(new ByteArrayInputStream(document.getBytes(UTF_8)), maxBytes, new TarballLinks(links));
    }

    private static String rewritten(final String document) throws IOException {
        try (var rewritten = rewriting(document, Long.MAX_VALUE, version -> LINK + version)) {
            return new String(rewritten.readAllBytes(), UTF_8);
        }
    }
}
