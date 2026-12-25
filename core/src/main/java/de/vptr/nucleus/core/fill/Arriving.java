package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.Optional;

import de.vptr.nucleus.core.store.StagedBlob;

/**
 * Content that is still being written and that nobody has verified.
 *
 * @param length
 *            the length its upstream declared
 * @param contentType
 *            the media type its upstream gave
 */
record Arriving(StagedBlob staged, long length, Optional<String> contentType) implements Content {

    /**
     * How many bytes at the end wait for the publication. Content no longer than this releases nothing before it, so it
     * is not passed on as arriving at all.
     */
    static final long HOLD_BACK = 64 * 1024;

    @Override
    public Description description() {
        return new Description(this.length, this.contentType, Optional.empty());
    }

    @Override
    public long released() {
        return Math.max(0, Math.min(this.staged.size(), this.length - HOLD_BACK));
    }

    @Override
    public FileChannel open() throws IOException {
        return this.staged.openReader();
    }
}
