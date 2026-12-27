package de.vptr.nucleus.core.npm;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.parse.Parsers;

/**
 * Where a version's tarball is and what it must hash to: the strings of its {@code dist}, as a registry's document
 * names them, not checked.
 *
 * <p>
 * Of two equal names the later replaces the earlier entirely, also with another type, as {@code JSON.parse} does it.
 * Both readers give nothing before the document was read to its end as one JSON object with nothing after it. They pass
 * on the exceptions of the stream and of {@link Parsers#json}'s parser as they are: a document that the parser refuses
 * ends in a {@code RefusedDocumentException}.
 */
record Dist(Optional<String> tarball, Optional<String> integrity, Optional<String> shasum) {

    /** Reads the value the parser is at. */
    @FunctionalInterface
    private interface Value<T> {

        T read(JsonParser parser) throws IOException;
    }

    /** From the document of one version; empty unless it names this version and has a {@code dist} object. */
    static Optional<Dist> ofVersion(final InputStream document, final String version) throws IOException {
        return document(document, parser -> {
            var named = Optional.<String>empty();
            var dist = Optional.<Dist>empty();
            for (var name = nextName(parser); name != null; name = nextName(parser)) {
                if ("version".equals(name)) {
                    named = string(parser);
                } else if ("dist".equals(name)) {
                    dist = of(parser);
                }
                parser.skipChildren();
            }
            return named.filter(version::equals).isPresent() ? dist : Optional.empty();
        });
    }

    /** From a package document; empty unless {@code versions.<version>.dist} is an object. */
    static Optional<Dist> ofPackage(final InputStream document, final String version) throws IOException {
        return document(document, root -> member(root, "versions",
                versions -> member(versions, version, one -> member(one, "dist", Dist::of))));
    }

    private static Optional<Dist> document(final InputStream document, final Value<Optional<Dist>> root)
            throws IOException {
        try (var parser = Parsers.json(document)) {
            RewrittenMetadata.requireObject(parser.nextToken());
            final var dist = root.read(parser);
            RewrittenMetadata.requireEnd(parser);
            return dist;
        }
    }

    /** What the last member of that name holds; empty if there is none, or the value here is not an object. */
    private static Optional<Dist> member(final JsonParser parser, final String wanted,
            final Value<Optional<Dist>> value) throws IOException {
        var dist = Optional.<Dist>empty();
        if (parser.currentToken() == JsonToken.START_OBJECT) {
            for (var name = nextName(parser); name != null; name = nextName(parser)) {
                if (wanted.equals(name)) {
                    dist = value.read(parser);
                }
                parser.skipChildren();
            }
        }
        return dist;
    }

    private static Optional<Dist> of(final JsonParser parser) throws IOException {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            return Optional.empty();
        }
        var tarball = Optional.<String>empty();
        var integrity = Optional.<String>empty();
        var shasum = Optional.<String>empty();
        for (var name = nextName(parser); name != null; name = nextName(parser)) {
            if ("tarball".equals(name)) {
                tarball = string(parser);
            } else if ("integrity".equals(name)) {
                integrity = string(parser);
            } else if ("shasum".equals(name)) {
                shasum = string(parser);
            }
            parser.skipChildren();
        }
        return Optional.of(new Dist(tarball, integrity, shasum));
    }

    /** The name of the object's next member, with the parser at its value; null at the object's end. */
    private static String nextName(final JsonParser parser) throws IOException {
        final var name = parser.nextFieldName();
        if (name != null) {
            parser.nextToken();
        }
        return name;
    }

    private static Optional<String> string(final JsonParser parser) throws IOException {
        return parser.currentToken() == JsonToken.VALUE_STRING ? Optional.of(parser.getText()) : Optional.empty();
    }
}
