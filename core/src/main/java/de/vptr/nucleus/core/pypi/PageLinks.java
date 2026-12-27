package de.vptr.nucleus.core.pypi;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.parse.RewrittenJson;

/**
 * Rewrites the JSON page of a project: in each entry of every root {@code files}, {@code url}, {@code core-metadata},
 * {@code dist-info-metadata} and {@code data-dist-info-metadata} are left out, and nucleus's own {@code url} and
 * {@code core-metadata} are written at the entry's end. An entry without a file name in the grammar is left out whole.
 *
 * <p>
 * Only at its end is it known whether an entry is written and what its link is, so each entry is held until then, as it
 * will be written, up to {@link #MAX_ENTRY} bytes. It serves one document.
 */
final class PageLinks implements RewrittenJson.Edit {

    /** The most bytes that one entry may take as rewritten. */
    static final int MAX_ENTRY = 64 << 10;

    /** The depth of an entry: below the root object and the array {@code files}. */
    private static final int ENTRY = 3;

    private final URI publicUrl;
    private final String project;
    /** The entry that the parser is in. */
    private Optional<Held> entry = Optional.empty();

    /** An entry as far as it was read: as it will be written, and what nucleus needs from it. */
    private record Held(ByteArrayOutputStream bytes, JsonGenerator writer, FileEntry.Builder file) {

        void checkSize() throws IOException {
            this.writer.flush();
            if (this.bytes.size() > MAX_ENTRY) {
                throw new IOException("An entry of the page is larger than allowed");
            }
        }
    }

    /**
     * For one reading of one page.
     *
     * @param publicUrl
     *            of the repository, ending in a slash
     * @param project
     *            the normalised name that was requested
     */
    PageLinks(final URI publicUrl, final String project) {
        this.publicUrl = publicUrl;
        this.project = project;
    }

    @Override
    public boolean apply(final JsonParser parser, final JsonGenerator generator) throws IOException {
        if (this.entry.isEmpty()) {
            return this.enter(parser);
        }
        final var held = this.entry.get();
        final var token = parser.currentToken();
        final var context = parser.getParsingContext();
        if (token == JsonToken.END_OBJECT && context.getNestingDepth() < ENTRY) {
            this.finish(held, generator);
            this.entry = Optional.empty();
            return true;
        }
        if (token == JsonToken.FIELD_NAME && context.getNestingDepth() == ENTRY && isReplaced(parser.currentName())) {
            final var name = parser.currentName();
            parser.nextToken();
            held.file().member(name, parser);
            parser.skipChildren();
            return true;
        }
        if (token.isStructStart() || token.isScalarValue()) {
            read(held.file(), parser, holder(parser));
        }
        RewrittenJson.copy(parser, held.writer());
        held.checkSize();
        return true;
    }

    /** Outside an entry: starts holding one at its start. */
    private boolean enter(final JsonParser parser) throws IOException {
        if (!startsEntry(parser)) {
            return false;
        }
        final var bytes = new ByteArrayOutputStream();
        final var writer = Parsers.jsonWriter(bytes);
        writer.writeStartObject();
        this.entry = Optional.of(new Held(bytes, writer, new FileEntry.Builder()));
        return true;
    }

    /** Whether an entry starts here; refuses a {@code files} that does not list entries. */
    private static boolean startsEntry(final JsonParser parser) throws IOException {
        final var token = parser.currentToken();
        if (!token.isStructStart() && !token.isScalarValue()) {
            return false;
        }
        final var holder = holder(parser);
        if (isFiles(holder) && token != JsonToken.START_ARRAY) {
            throw ProjectPage.noFiles();
        }
        final var element = holder.inArray() && isFiles(holder.getParent());
        if (element && token != JsonToken.START_OBJECT) {
            throw ProjectPage.noFiles();
        }
        return element;
    }

    /** Ends the held entry with nucleus's members and writes it, unless it has no file name to link to. */
    private void finish(final Held held, final JsonGenerator generator) throws IOException {
        final var file = held.file().build();
        if (file.isPresent()) {
            final var link = new PypiFile.Distribution(this.project, file.get().filename()).link(this.publicUrl);
            held.writer().writeStringField("url", link);
            writeMetadata(held.writer(), file.get().metadataDigests());
            held.writer().writeEndObject();
            held.checkSize();
            generator.writeRawValue(held.bytes().toString(UTF_8));
        }
        held.writer().close();
    }

    /** What the value that the parser is at is in; for an object or an array that is not the parser's context. */
    private static JsonStreamContext holder(final JsonParser parser) {
        final var context = parser.getParsingContext();
        return parser.currentToken().isStructStart() ? context.getParent() : context;
    }

    /** Takes what nucleus needs from a value that stays in the entry. */
    private static void read(final FileEntry.Builder file, final JsonParser parser, final JsonStreamContext holder)
            throws IOException {
        final var depth = holder.getNestingDepth();
        final var name = holder.getCurrentName();
        if (depth == ENTRY && "filename".equals(name)) {
            file.member(name, parser);
        } else if (depth == ENTRY && "hashes".equals(name)) {
            file.newHashes();
        } else if (depth == ENTRY + 1 && holder.inObject() && "hashes".equals(holder.getParent().getCurrentName())) {
            file.hash(name, parser);
        }
    }

    private static void writeMetadata(final JsonGenerator writer, final Set<Digest> digests) throws IOException {
        if (digests.isEmpty()) {
            writer.writeBooleanField("core-metadata", false);
        } else {
            writer.writeObjectFieldStart("core-metadata");
            for (final var digest : digests) {
                writer.writeStringField(digest.algorithm().label(), digest.hex());
            }
            writer.writeEndObject();
        }
    }

    /** Whether this is the value of the root's {@code files}. */
    private static boolean isFiles(final JsonStreamContext holder) {
        return holder.getNestingDepth() == 1 && "files".equals(holder.getCurrentName());
    }

    private static boolean isReplaced(final String name) {
        return switch (name) {
            case "url", "core-metadata", "dist-info-metadata", "data-dist-info-metadata" -> true;
            default -> false;
        };
    }
}
