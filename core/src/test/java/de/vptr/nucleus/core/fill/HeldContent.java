package de.vptr.nucleus.core.fill;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;

/** Content that notes that it was read, and gives nothing out before the latch is open. */
public final class HeldContent extends FilterInputStream {

    private final CountDownLatch reading;
    private final CountDownLatch open;
    private volatile boolean wasRead;

    /** Counts {@code reading} down at its first read, and then waits for {@code open}. */
    public HeldContent(final byte[] content, final CountDownLatch reading, final CountDownLatch open) {
        super(new ByteArrayInputStream(content));
        this.reading = reading;
        this.open = open;
    }

    /** Whether anybody asked for a byte of it. */
    public boolean wasRead() {
        return this.wasRead;
    }

    @Override
    public int read() throws IOException {
        this.hold();
        return super.read();
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        this.hold();
        return super.read(buffer, offset, length);
    }

    private void hold() throws IOException {
        if (!this.wasRead) {
            this.wasRead = true;
            this.reading.countDown();
        }
        try {
            this.open.await();
        } catch (final InterruptedException e) {
            throw new IOException(e);
        }
    }
}
