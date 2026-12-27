package de.vptr.nucleus.app.fill;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Optional;

import de.vptr.nucleus.core.fill.BlobReader;

/**
 * The content of a reader as a stream. Once a read failed, every further one throws the same, so that whoever swallows
 * a failure cannot take the content for whole. Closing does nothing: the reader is closed by whoever opened it.
 */
final class ContentStream extends InputStream {

    private final BlobReader reader;
    private Optional<IOException> failure = Optional.empty();

    ContentStream(final BlobReader reader) {
        this.reader = reader;
    }

    @Override
    public int read() throws IOException {
        final var single = new byte[1];
        return this.read(single, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(single[0]);
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        final var target = ByteBuffer.wrap(buffer, offset, length);
        this.checkFailed();
        try {
            // The reader would wait for a byte even with no room for one.
            return target.hasRemaining() ? this.reader.read(target) : 0;
        } catch (final IOException e) {
            this.failure = Optional.of(e);
            throw e;
        }
    }

    /** Throws what a read threw before, if one did. */
    void checkFailed() throws IOException {
        if (this.failure.isPresent()) {
            throw this.failure.get();
        }
    }
}
