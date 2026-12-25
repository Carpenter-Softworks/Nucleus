package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/** The file system operations that the store's safety rests on, replaceable in tests. */
class FileOps {

    /** Makes the file's content durable. */
    void syncFile(final FileChannel channel) throws IOException {
        channel.force(true);
    }

    /** Moves a file atomically within one file system, replacing the target. */
    void rename(final Path source, final Path target) throws IOException {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Makes the directory's entries durable. */
    void syncDirectory(final Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /** Deletes a file, if it is there. */
    void delete(final Path file) throws IOException {
        Files.deleteIfExists(file);
    }

    /** How many bytes files in the directory can still grow by; zero if that cannot be told. */
    long usableSpace(final Path directory) {
        return directory.toFile().getUsableSpace();
    }
}
