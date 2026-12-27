package de.vptr.nucleus.core.oci;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.vptr.nucleus.core.parse.Parsers;

class OciErrorTest {

    @ParameterizedTest
    @CsvSource({ "UNAUTHORIZED, authentication required", "DENIED, requested access to the resource is denied",
            "MANIFEST_UNKNOWN, manifest unknown", "BLOB_UNKNOWN, blob unknown to registry",
            "NAME_UNKNOWN, repository name not known to registry" })
    void isDocumentWithThisOneError(final OciError error, final String message) throws IOException {
        final var tokens = new ArrayList<String>();
        final var bytes = error.json().getBytes(StandardCharsets.UTF_8);
        try (var parser = Parsers.json(new ByteArrayInputStream(bytes))) {
            var token = parser.nextToken();
            while (token != null) {
                tokens.add(parser.getText());
                token = parser.nextToken();
            }
            assertNull(parser.nextToken());
        }

        assertEquals(List.of("{", "errors", "[", "{", "code", error.name(), "message", message, "}", "]", "}"), tokens);
    }
}
