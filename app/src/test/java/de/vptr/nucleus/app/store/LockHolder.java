package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

import org.jboss.logging.Logger;

/**
 * Another process that holds the lock on the file named by its argument. It logs {@link #LOCKED} once it does, and
 * holds it until it is killed or its input ends. It fails with {@link #REFUSED} if the lock is held elsewhere.
 */
public final class LockHolder {

    /** The end of the line that says that the lock is held. */
    static final String LOCKED = "holds the lock";

    /** What the failure says if another process holds the lock. */
    static final String REFUSED = "the lock is held elsewhere";

    private LockHolder() {
    }

    /** Locks the file named by the only argument. */
    public static void main(final String[] args) throws IOException {
        try (var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            Objects.requireNonNull(channel.tryLock(), REFUSED);
            Logger.getLogger(LockHolder.class).info(LOCKED);
            System.in.read();
        }
    }
}
