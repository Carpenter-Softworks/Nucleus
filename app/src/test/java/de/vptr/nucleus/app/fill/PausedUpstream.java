package de.vptr.nucleus.app.fill;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import de.vptr.nucleus.core.digest.Digester;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.UpstreamResponse;

/** An upstream that sends the first 64 KiB and then nothing, not even the end, until the test resumes it. */
final class PausedUpstream implements ContentSource {

    private final CountDownLatch resumed = new CountDownLatch(1);
    private final AtomicInteger fetches = new AtomicInteger();
    private final byte[] declared;
    private final byte[] sent;

    /** Declares the length and digest of one content and sends another. */
    PausedUpstream(final byte[] declared, final byte[] sent) {
        this.declared = declared;
        this.sent = sent;
    }

    PausedUpstream(final byte[] content) {
        this(content, content);
    }

    PausedUpstream resume() {
        this.resumed.countDown();
        return this;
    }

    int fetches() {
        return this.fetches.get();
    }

    @Override
    public UpstreamResponse fetch() throws IOException {
        this.fetches.incrementAndGet();
        final var digester = new Digester(Set.of());
        digester.update(this.declared, 0, this.declared.length);
        return new UpstreamResponse(new Body(), OptionalLong.of(this.declared.length), Set.of(digester.verify()));
    }

    private final class Body extends ByteArrayInputStream {

        Body() {
            super(PausedUpstream.this.sent);
        }

        @Override
        public synchronized int read(final byte[] buffer, final int offset, final int length) {
            if (this.pos > 0) {
                try {
                    PausedUpstream.this.resumed.await();
                } catch (final InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            return super.read(buffer, offset, length);
        }
    }
}
