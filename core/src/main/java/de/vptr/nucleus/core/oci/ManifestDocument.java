package de.vptr.nucleus.core.oci;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Optional;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.parse.Parsers;

/**
 * What a manifest has to be to be served: one JSON object, followed by nothing, without a member named {@code urls} at
 * any depth. A client fetches a layer with such a member from where it says, past the cache, and the clients' JSON
 * library matches the names of members without regard to case. Nothing else of the document is looked at.
 */
final class ManifestDocument {

    /** As {@code equalsIgnoreCase} compares, so that a long s (U+017F) counts as an s. */
    private static final Pattern URLS = Pattern.compile("urls", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private ManifestDocument() {
    }

    /**
     * Why the document is refused, empty if it is not. The reason is a fixed text: nothing of the document or of the
     * parser's failure is in it.
     */
    static Optional<String> refusal(final byte[] document) {
        // Reading in a method of its own: JaCoCo does not see through a try with resources that has two returns.
        try (var parser = Parsers.json(new ByteArrayInputStream(document))) {
            return refusal(parser);
        } catch (final IOException _) { // its message can quote the document
            return Optional.of("not a manifest that is one JSON object");
        }
    }

    private static Optional<String> refusal(final JsonParser parser) throws IOException {
        Parsers.requireObject(parser.nextToken());
        while (!parser.getParsingContext().inRoot()) {
            if (parser.nextToken() == JsonToken.FIELD_NAME && URLS.matcher(parser.currentName()).matches()) {
                return Optional.of("a manifest that names external URLs");
            }
        }
        Parsers.requireEnd(parser);
        return Optional.empty();
    }
}
