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
 * any depth, and without one named {@code data} other than {@link #EMPTY_OBJECT}. A client fetches a layer with
 * {@code urls} from where they say, past the cache, and takes what {@code data} embeds without asking for it, so that
 * neither this check nor a deny rule sees it. The clients' JSON library matches the names of members without regard to
 * case. Nothing else of the document is looked at.
 */
final class ManifestDocument {

    /** As {@code equalsIgnoreCase} compares, so that a long s (U+017F) counts as an s. */
    private static final Pattern URLS = Pattern.compile("urls", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern DATA = Pattern.compile("data", Pattern.CASE_INSENSITIVE);

    /** The Base64 of {@code {}}, which artifacts without a configuration embed as theirs. */
    private static final String EMPTY_OBJECT = "e30=";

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
            if (parser.nextToken() == JsonToken.FIELD_NAME) {
                final var name = parser.currentName();
                if (URLS.matcher(name).matches()) {
                    return Optional.of("a manifest with a member \"urls\"");
                }
                if (DATA.matcher(name).matches() && !EMPTY_OBJECT.equals(parser.nextTextValue())) {
                    return Optional.of("a manifest with a member \"data\" other than \"e30=\"");
                }
            }
        }
        Parsers.requireEnd(parser);
        return Optional.empty();
    }
}
