package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The images of {@code compose.images.yaml}, the one list of them. Only the lines that name a service and its image are
 * read, in the layout the file has.
 */
final class Images {

    /** Relative to the module, where surefire and failsafe run the tests. */
    private static final Path FILE = Path.of("compose.images.yaml");

    private static final Pattern SERVICE = Pattern.compile(" {2}(?<name>[\\w.-]+):");

    private static final Pattern IMAGE = Pattern.compile(" {4}image: (?<reference>\\S+)");

    private Images() {
    }

    /** Returns the image of a service, as tag and digest, or as tag alone if it is built on this machine. */
    static String of(final String service) {
        final var reference = all().get(service);
        if (reference == null || reference.isEmpty()) {
            throw new IllegalArgumentException("No image for service " + service + " in " + FILE);
        }
        return reference;
    }

    /** Returns every service with its image, which is empty for a service that names none. */
    static Map<String, String> all() {
        final var images = new LinkedHashMap<String, String>();
        var service = "";
        try {
            for (final var line : Files.readAllLines(FILE)) {
                final var name = SERVICE.matcher(line);
                final var image = IMAGE.matcher(line);
                if (name.matches()) {
                    service = name.group("name");
                    images.put(service, "");
                } else if (image.matches()) {
                    images.put(service, image.group("reference"));
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return images;
    }
}
