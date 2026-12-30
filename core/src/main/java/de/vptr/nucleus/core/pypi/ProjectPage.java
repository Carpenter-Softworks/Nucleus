package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.parse.JsonObjects.nextName;
import static de.vptr.nucleus.core.parse.JsonObjects.string;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.JsonObjects;

/**
 * Reads the upstream's JSON page of a project. An entry of {@code files} without a file name in the grammar is left
 * out. Of two {@code files} or {@code project-status} the later replaces the earlier. Nothing is returned before the
 * page was read to its end as one JSON object with nothing after it; a {@code files} that is not an array of objects
 * fails the reading. The exceptions of the page's stream and of the parser leave as they are.
 */
final class ProjectPage {

    /** What is done with one entry. */
    @FunctionalInterface
    interface Adding<T> {

        void add(T files, FileEntry file) throws IOException;
    }

    /**
     * What was made of the entries, and the {@code status} and {@code reason} of {@code project-status}, where they are
     * strings.
     */
    record Listing<T>(T files, Optional<String> status, Optional<String> reason) {
    }

    private record Status(Optional<String> status, Optional<String> reason) {
    }

    private ProjectPage() {
    }

    /** The entry of that file name, the last of equal ones. Closes the page. */
    static Optional<FileEntry> find(final InputStream page, final String filename) throws IOException {
        final Adding<AtomicReference<FileEntry>> keep = (found, file) -> {
            if (file.filename().equals(filename)) {
                found.set(file);
            }
        };
        return Optional.ofNullable(read(page, AtomicReference<FileEntry>::new, keep).files().get());
    }

    /**
     * Passes every entry to {@code adding} as it is read, in the page's order, and holds none of them. Each
     * {@code files} of the page starts anew with what {@code start} gives. Closes the page.
     */
    static <T> Listing<T> read(final InputStream page, final Supplier<T> start, final Adding<T> adding)
            throws IOException {
        return JsonObjects.read(page, parser -> {
            var files = start.get();
            var status = new Status(Optional.empty(), Optional.empty());
            for (var name = nextName(parser); name != null; name = nextName(parser)) {
                if ("files".equals(name)) {
                    files = start.get();
                    entries(parser, files, adding);
                } else if ("project-status".equals(name)) {
                    status = status(parser);
                }
                parser.skipChildren();
            }
            return new Listing<>(files, status.status(), status.reason());
        });
    }

    /** Reads the value of {@code project-status}, which says nothing unless it is an object. */
    private static Status status(final JsonParser parser) throws IOException {
        var status = Optional.<String>empty();
        var reason = Optional.<String>empty();
        if (parser.currentToken() == JsonToken.START_OBJECT) {
            for (var name = nextName(parser); name != null; name = nextName(parser)) {
                if ("status".equals(name)) {
                    status = string(parser);
                } else if ("reason".equals(name)) {
                    reason = string(parser);
                }
                parser.skipChildren();
            }
        }
        return new Status(status, reason);
    }

    /** The failure for a {@code files} that is not a list of entries. */
    static IOException noFiles() {
        return new RefusedContentException("The page does not list its files as objects");
    }

    /** Reads the value of {@code files}, up to and including its end. */
    private static <T> void entries(final JsonParser parser, final T files, final Adding<T> adding) throws IOException {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw noFiles();
        }
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() != JsonToken.START_OBJECT) {
                throw noFiles();
            }
            final var entry = new FileEntry.Builder();
            for (var name = nextName(parser); name != null; name = nextName(parser)) {
                entry.member(name, parser);
                parser.skipChildren();
            }
            final var file = entry.build();
            if (file.isPresent()) {
                adding.add(files, file.get());
            }
        }
    }
}
