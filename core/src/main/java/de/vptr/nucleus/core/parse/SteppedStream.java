package de.vptr.nucleus.core.parse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * A stream that is made part by part while it is read, and that a failure ends for good: after an exception, and after
 * {@link #close()}, every read fails.
 */
abstract class SteppedStream extends InputStream {

    /** The text of the exception that a read throws after a failure. */
    private static final String FAILED = "The stream failed or was closed before";

    /** The part that is being read. */
    private InputStream ready = InputStream.nullInputStream();
    /** Set while anything is read, and left set by a failure and by {@link #close()}. */
    private boolean broken;

    /** Makes the next part, which may be empty; no part once the stream has ended, however often it is asked. */
    abstract Optional<InputStream> step() throws IOException;

    /** Takes what was written so far as a part. */
    static Optional<InputStream> taken(final ByteArrayOutputStream written) {
        final var part = new ByteArrayInputStream(written.toByteArray());
        written.reset();
        return Optional.of(part);
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        if (this.broken) {
            throw new IOException(FAILED);
        }
        // Without a step: InputStream.readNBytes(int) asks for nothing once it has all it wanted.
        if (length == 0) {
            return 0;
        }
        this.broken = true;
        var read = this.ready.read(buffer, offset, length);
        while (read < 0) {
            final var part = this.step();
            if (part.isEmpty()) {
                // The part before may refuse to be read once its end was passed.
                this.ready = InputStream.nullInputStream();
                break;
            }
            this.ready = part.get();
            read = this.ready.read(buffer, offset, length);
        }
        this.broken = false;
        return read;
    }

    @Override
    public int read() throws IOException {
        final var one = new byte[1];
        return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    /** Ends reading. An overriding method calls this and closes what it reads from. */
    @Override
    public void close() throws IOException {
        this.broken = true;
    }
}
