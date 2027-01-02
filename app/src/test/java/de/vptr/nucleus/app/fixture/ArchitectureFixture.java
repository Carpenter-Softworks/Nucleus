package de.vptr.nucleus.app.fixture;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.IntFunction;
import java.util.function.Predicate;

import de.vptr.nucleus.core.parse.ParsePlaces;
import io.quarkus.qute.RawString;

/**
 * Deliberate deletions of files, further parse places and a {@code RawString}, never scanned as production code and
 * never run.
 */
public final class ArchitectureFixture {

    private ArchitectureFixture() {
    }

    public static void delete(final Path file) throws IOException {
        Files.delete(file);
    }

    public static boolean deleteIfExists(final Path file) throws IOException {
        return Files.deleteIfExists(file);
    }

    public static boolean fileDelete(final File file) {
        return file.delete();
    }

    public static void deleteOnExit(final File file) {
        file.deleteOnExit();
    }

    public static void deleteOnClose(final Path file) throws IOException {
        Files.newInputStream(file, StandardOpenOption.DELETE_ON_CLOSE).close();
    }

    public static Predicate<File> deleteViaReference() {
        return File::delete;
    }

    public static ParsePlaces parsePlaces() {
        return new ParsePlaces(1);
    }

    public static IntFunction<ParsePlaces> parsePlacesViaReference() {
        return ParsePlaces::new;
    }

    public static Object rawString(final String html) {
        return new RawString(html);
    }
}
