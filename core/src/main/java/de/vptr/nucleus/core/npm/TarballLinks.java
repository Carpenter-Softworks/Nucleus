package de.vptr.nucleus.core.npm;

import java.io.IOException;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.parse.RewrittenJson;

/**
 * Replaces the tarball links of a package document: every {@code versions.<version>.dist.tarball}, each time it
 * appears, since a client takes the last of two equal names.
 */
record TarballLinks(Links links) implements RewrittenJson.Edit {

    /** The link that replaces the one of a version. */
    @FunctionalInterface
    interface Links {

        /** Throws for a version key that cannot be served. */
        String of(String version) throws IOException;
    }

    /** At the name of a link, leaves out its value and writes the replacement. */
    @Override
    public boolean apply(final JsonParser parser, final JsonGenerator generator) throws IOException {
        final var context = parser.getParsingContext();
        if (parser.currentToken() != JsonToken.FIELD_NAME || !isLink(context)) {
            return false;
        }
        parser.nextToken();
        parser.skipChildren();
        generator.writeStringField("tarball", this.links.of(context.getParent().getParent().getCurrentName()));
        return true;
    }

    /** Whether the name just read is {@code tarball} in {@code versions.<version>.dist}. */
    private static boolean isLink(final JsonStreamContext dist) {
        // The root object is at depth 1, so this one has three objects or arrays around it.
        if (dist.getNestingDepth() != 4 || !"tarball".equals(dist.getCurrentName())) {
            return false;
        }
        final var version = dist.getParent();
        final var versions = version.getParent();
        // Only the value of a name has a current name around it; an array of versions has none.
        return "dist".equals(version.getCurrentName()) && versions.inObject()
                && "versions".equals(versions.getParent().getCurrentName());
    }
}
