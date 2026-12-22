package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.nio.channels.FileChannel;

import de.vptr.nucleus.core.store.StagedBlob;

/**
 * Content that is still being written and that nobody has verified.
 *
 * @param length
 *            the length its upstream declared
 */
record Arriving(StagedBlob staged, long length) implements Content {

    /** How many bytes at the end wait for the publication. */
    private static final long HOLD_BACK = 64 * 1024;

    @Override
    public long released() {
        return Math.max(0, Math.min(this.staged.size(), this.length - HOLD_BACK));
    }

    @Override
    public FileChannel open() throws IOException {
        return this.staged.openReader();
    }
}
