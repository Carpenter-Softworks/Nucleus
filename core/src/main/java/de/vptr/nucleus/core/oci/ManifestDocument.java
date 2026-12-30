package de.vptr.nucleus.core.oci;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.JsonObjects;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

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
     * Throws for a document that is refused, with a fixed text: nothing of the document is in it.
     *
     * @throws RefusedDocumentException
     *             if the parser refuses it
     */
    static void check(final byte[] document) throws IOException {
        // That it returns is what counts: a document that was read to its end is served as it came.
        JsonObjects.read(new ByteArrayInputStream(document), parser -> {
            while (!parser.getParsingContext().inRoot()) {
                if (parser.nextToken() == JsonToken.FIELD_NAME) {
                    checkMember(parser);
                }
            }
            return document;
        });
    }

    private static void checkMember(final JsonParser parser) throws IOException {
        final var name = parser.currentName();
        if (URLS.matcher(name).matches()) {
            throw new RefusedContentException("A member \"urls\"");
        }
        if (DATA.matcher(name).matches() && !EMPTY_OBJECT.equals(parser.nextTextValue())) {
            throw new RefusedContentException("A member \"data\" other than \"e30=\"");
        }
    }
}
