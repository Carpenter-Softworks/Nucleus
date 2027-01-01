package de.vptr.nucleus.core.oci;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.InspectedJson;
import de.vptr.nucleus.core.parse.JsonObjects;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

/**
 * What a manifest has to be to be served: one JSON object, followed by nothing, without a member named {@code urls} at
 * any depth, and without one named {@code data} other than {@link #EMPTY_OBJECT}, save for the configuration that an
 * image manifest embeds. A client fetches a layer with {@code urls} from where they say, past the cache, and takes what
 * {@code data} embeds without asking for it, so that neither this check nor a deny rule sees it.
 *
 * <p>
 * The {@code data} of the {@code config} of an image manifest passes if that {@code config} has the media type of an
 * image configuration and the digest and size of exactly these bytes. So what the clients take without asking is what
 * its digest says, and a deny rule can go by its SHA-256. The clients' JSON library matches the names of members
 * without regard to case and takes the last of several, so each member that is looked at is there once, in its usual
 * spelling. Nothing else of the document is looked at.
 *
 * <p>
 * containerd keeps content by its digest alone and reads it as whatever the next descriptor says, so a blob or an
 * embedded configuration can be read as a manifest. Both are therefore refused if they are a JSON object with such a
 * {@code urls} or {@code data} where a client takes a descriptor from: directly in the root's {@code config},
 * {@code layers} or {@code manifests}, or directly in an entry of a list there. Elsewhere these names are ordinary ones
 * there. Both are also refused if they begin like a JSON object and {@link InspectedJson} cannot read them, since a
 * client may.
 */
final class ManifestDocument {

    /** As {@code equalsIgnoreCase} compares, so that a long s (U+017F) counts as an s. */
    private static final Pattern URLS = Pattern.compile("urls", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern DATA = Pattern.compile("data", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONFIG = Pattern.compile("config", Pattern.CASE_INSENSITIVE);

    /** The members of the root whose descriptors a client follows. */
    private static final Pattern DESCRIPTORS =
            Pattern.compile("config|layers|manifests", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** The Base64 of {@code {}}, which artifacts without a configuration embed as theirs. */
    private static final String EMPTY_OBJECT = "e30=";

    /** The members of a {@code config} that says what it embeds, each with the kind of value it has to have. */
    private static final Map<String, JsonToken> DESCRIPTION = Map.of("mediaType", JsonToken.VALUE_STRING, "digest",
            JsonToken.VALUE_STRING, "size", JsonToken.VALUE_NUMBER_INT, "data", JsonToken.VALUE_STRING);
    private static final List<String> CONFIGURATION_TYPES =
            List.of("application/vnd.oci.image.config.v1+json", "application/vnd.docker.container.image.v1+json");

    private ManifestDocument() {
    }

    /**
     * Throws for a document that is refused, with a fixed text: nothing of the document is in it.
     *
     * @param image
     *            whether the document is served as an image manifest, not as an index
     * @return the SHA-256 of the configuration that the document embeds, empty if it embeds none or only the empty
     *         object
     * @throws RefusedDocumentException
     *             if the parser refuses it
     */
    static Optional<Digest> check(final byte[] document, final boolean image) throws IOException {
        // The first pass reads to the end, so that a document that is not well-formed is refused as one.
        final boolean embeds = JsonObjects.read(new ByteArrayInputStream(document), parser -> {
            var configuration = false;
            while (!parser.getParsingContext().inRoot()) {
                if (parser.nextToken() == JsonToken.FIELD_NAME) {
                    configuration |= checkMember(parser, image);
                }
            }
            return configuration;
        });
        return embeds ? Optional.of(configuration(document)) : Optional.empty();
    }

    /**
     * The blob, byte for byte, which fails while it is read if it is refused, see the class. Use nothing from it before
     * its end.
     */
    static InputStream blob(final InputStream content) {
        return new InspectedJson(content, ManifestDocument::checkPlace);
    }

    /** Whether a client can read content with this first byte, or -1 for none, as a manifest. */
    static boolean canBeginWith(final int first) {
        return first >= 0 && "{ \t\r\n".indexOf(first) >= 0;
    }

    /** Refuses the {@code urls} or {@code data} of a descriptor that a client would follow. */
    private static void checkPlace(final JsonParser parser) throws IOException {
        if (parser.currentToken() != JsonToken.FIELD_NAME || !inDescriptor(parser.getParsingContext())) {
            return;
        }
        if (URLS.matcher(parser.currentName()).matches()) {
            throw new RefusedContentException("A member \"urls\" as in a manifest");
        }
        if (DATA.matcher(parser.currentName()).matches() && !EMPTY_OBJECT.equals(parser.nextTextValue())) {
            throw new RefusedContentException("A member \"data\" as in a manifest, other than \"e30=\"");
        }
    }

    /** Whether the object with this context is a value that holds a descriptor, or an entry of an array that does. */
    private static boolean inDescriptor(final JsonStreamContext object) {
        return isMemberOfRoot(object.getParent().inArray() ? object.getParent() : object, DESCRIPTORS);
    }

    /** Whether the object or array with this context is the value of a member of the root with such a name. */
    private static boolean isMemberOfRoot(final JsonStreamContext value, final Pattern names) {
        final var root = value.getParent();
        return root.inObject() && root.getParent().inRoot() && names.matcher(root.getCurrentName()).matches();
    }

    /** Whether the member is the {@code data} of a configuration, which is still to be checked. */
    private static boolean checkMember(final JsonParser parser, final boolean image) throws IOException {
        final var name = parser.currentName();
        if (URLS.matcher(name).matches()) {
            throw new RefusedContentException("A member \"urls\"");
        }
        if (!DATA.matcher(name).matches()) {
            return false;
        }
        // Asked before the value is read, which can open a context of its own.
        final var configuration = image && isMemberOfRoot(parser.getParsingContext(), CONFIG);
        if (EMPTY_OBJECT.equals(parser.nextTextValue())) {
            return false;
        }
        if (!configuration) {
            throw new RefusedContentException("A member \"data\" other than \"e30=\"");
        }
        return true;
    }

    /** The second pass: the SHA-256 of what the one {@code config} of the root embeds, if it describes it. */
    private static Digest configuration(final byte[] document) throws IOException {
        return JsonObjects.read(new ByteArrayInputStream(document), parser -> {
            Optional<Digest> embedded = Optional.empty();
            for (var name = JsonObjects.nextName(parser); name != null; name = JsonObjects.nextName(parser)) {
                if (CONFIG.matcher(name).matches()) {
                    require(embedded.isEmpty() && "config".equals(name)
                            && parser.currentToken() == JsonToken.START_OBJECT);
                    embedded = Optional.of(described(parser));
                } else {
                    parser.skipChildren();
                }
            }
            return embedded.orElseThrow(ManifestDocument::undescribed);
        });
    }

    /** The SHA-256 of the {@code data} of the object that the parser is at, whose other members have to describe it. */
    private static Digest described(final JsonParser parser) throws IOException {
        final var values = new HashMap<String, String>();
        for (var name = JsonObjects.nextName(parser); name != null; name = JsonObjects.nextName(parser)) {
            final var known = DESCRIPTION.keySet().stream().filter(name::equalsIgnoreCase).findAny();
            if (known.isPresent()) {
                require(known.get().equals(name) && parser.currentToken() == DESCRIPTION.get(name)
                        && values.put(name, parser.getText()) == null);
            }
            parser.skipChildren();
        }
        require(values.size() == DESCRIPTION.size() && CONFIGURATION_TYPES.contains(values.get("mediaType")));
        final var data = Objects.requireNonNull(values.get("data"));
        final var bytes = decoded(data);
        final var sha256 = Digest.sha256Of(bytes);
        final var sha512 =
                Digest.ofBytes(DigestAlgorithm.SHA512, DigestAlgorithm.SHA512.newMessageDigest().digest(bytes));
        // Only the canonical Base64, which every client reads as the same bytes. The size is compared as text: the
        // parser refuses to give a large number.
        require(Base64.getEncoder().encodeToString(bytes).equals(data)
                && Integer.toString(bytes.length).equals(values.get("size"))
                && List.of(sha256.toString(), sha512.toString()).contains(values.get("digest")));
        try (var configuration = blob(new ByteArrayInputStream(bytes))) {
            configuration.transferTo(OutputStream.nullOutputStream());
        }
        return sha256;
    }

    private static byte[] decoded(final String data) throws RefusedContentException {
        try {
            return Base64.getDecoder().decode(data);
        } catch (final IllegalArgumentException _) {
            // Its message can quote the document.
            throw undescribed();
        }
    }

    private static void require(final boolean described) throws RefusedContentException {
        if (!described) {
            throw undescribed();
        }
    }

    private static RefusedContentException undescribed() {
        return new RefusedContentException("An embedded configuration that its type, digest and size do not describe");
    }
}
