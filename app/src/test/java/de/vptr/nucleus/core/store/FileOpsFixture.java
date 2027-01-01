package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.nio.file.Path;

/**
 * A deliberate removal from the store, never scanned as production code and never run. It is in the store's package
 * because {@code FileOps} is package-private, and it calls the real method, so that a rename stops it from compiling
 * instead of leaving the fence silently empty.
 */
public final class FileOpsFixture {

    private FileOpsFixture() {
    }

    public static void deletion(final FileOps files, final Path file) throws IOException {
        files.delete(file);
    }

    /** No violation: the rule is about deleting alone. */
    public static long usableSpace(final FileOps files, final Path directory) {
        return files.usableSpace(directory);
    }
}
