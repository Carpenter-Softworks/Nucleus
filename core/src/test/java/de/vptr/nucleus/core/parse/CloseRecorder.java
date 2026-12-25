package de.vptr.nucleus.core.parse;

import java.io.ByteArrayInputStream;

/** Counts how often it is closed. */
final class CloseRecorder extends ByteArrayInputStream {

    int closed;

    CloseRecorder(final byte[] content) {
        super(content);
    }

    @Override
    public void close() {
        this.closed++;
    }
}
