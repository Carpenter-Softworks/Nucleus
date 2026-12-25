package de.vptr.nucleus.app.fill;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import de.vptr.nucleus.core.digest.Digester;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.UpstreamResponse;

/**
 * An upstream that sends the first 64 KiB, or nothing if it is silent, and then nothing more, not even the end, until
 * the test resumes it.
 */
final class PausedUpstream implements ContentSource {

    private final CountDownLatch resumed = new CountDownLatch(1);
    private final AtomicInteger fetches = new AtomicInteger();
    private final byte[] sent;
    private final byte[] declared;
    private boolean silent;
    private boolean declaresLength = true;
    private boolean declaresDigest = true;
    private Optional<String> contentType = Optional.empty();

    /** Sends one content and declares the length and digest of another. */
    PausedUpstream(final byte[] sent, final byte[] declared) {
        this.sent = sent;
        this.declared = declared;
    }

    PausedUpstream(final byte[] content) {
        this(content, content);
    }

    PausedUpstream silent() {
        this.silent = true;
        return this;
    }

    PausedUpstream withoutLength() {
        this.declaresLength = false;
        return this;
    }

    PausedUpstream withoutDigest() {
        this.declaresDigest = false;
        return this;
    }

    PausedUpstream type(final String type) {
        this.contentType = Optional.of(type);
        return this;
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
        return new UpstreamResponse(new Body(),
                this.declaresLength ? OptionalLong.of(this.declared.length) : OptionalLong.empty(), this.contentType,
                this.declaresDigest ? Set.of(digester.verify()) : Set.of());
    }

    private final class Body extends ByteArrayInputStream {

        Body() {
            super(PausedUpstream.this.sent);
        }

        @Override
        public synchronized int read(final byte[] buffer, final int offset, final int length) {
            if (this.pos > 0 || PausedUpstream.this.silent) {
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
