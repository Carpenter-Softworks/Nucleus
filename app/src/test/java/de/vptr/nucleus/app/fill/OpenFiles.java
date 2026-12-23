package de.vptr.nucleus.app.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumingThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The files this process holds open. */
final class OpenFiles {

    private OpenFiles() {
    }

    /**
     * Checks that no file in the directory is open. Only Linux lists the open files here, so elsewhere this checks
     * nothing. The garbage collector closes an unreachable channel in time, so this is surest right after what should
     * have closed it.
     */
    static void assertNoneIn(final Path directory) throws IOException {
        final var descriptors = Path.of("/proc/self/fd");
        final var real = directory.toRealPath();
        assumingThat(Files.isDirectory(descriptors), () -> {
            try (var links = Files.list(descriptors)) {
                final var targets = links.map(link -> {
                    try {
                        return Files.readSymbolicLink(link);
                    } catch (final IOException e) {
                        // Closed since it was listed, such as the listing itself.
                        return link;
                    }
                });
                assertEquals(List.of(), targets.filter(file -> file.startsWith(real)).toList());
            }
        });
    }
}
