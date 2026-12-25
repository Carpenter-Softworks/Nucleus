package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

import org.jboss.logging.Logger;

/**
 * Another process that holds the lock on the file named by its argument. It logs {@link #LOCKED} once it does, and
 * holds it until it is killed or its input ends.
 */
public final class LockHolder {

    /** The end of the line that says that the lock is held. */
    static final String LOCKED = "holds the lock";

    private LockHolder() {
    }

    /** Locks the file named by the only argument. */
    public static void main(final String[] args) throws IOException {
        try (var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            Objects.requireNonNull(channel.tryLock());
            Logger.getLogger(LockHolder.class).info(LOCKED);
            System.in.read();
        }
    }
}
