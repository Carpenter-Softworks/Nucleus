package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.atomic.AtomicInteger;

import de.vptr.nucleus.core.digest.Digest;

/** An upstream whose body does nothing until the test feeds it the next step. */
final class FedUpstream extends InputStream implements ContentSource {

    private static final int CHUNK = 64 * 1024;

    /** What the body does when it is read. */
    @FunctionalInterface
    interface Step {
        int read(byte[] buffer, int offset) throws IOException;
    }

    private final LinkedTransferQueue<Step> steps = new LinkedTransferQueue<>();
    private final AtomicInteger fetches = new AtomicInteger();
    private final OptionalLong length;
    private final Set<Digest> advertised;
    private volatile HookedIndex.Hook onClose = () -> {
    };

    FedUpstream(final OptionalLong length, final Digest... advertised) {
        this.length = length;
        this.advertised = Set.of(advertised);
    }

    /** Declares the length and the digest of the content, which is not sent yet. */
    FedUpstream(final byte[] content) {
        this(OptionalLong.of(content.length), Contents.sha256(content));
    }

    /** Gives a part of the content, at most 64 KiB, which is what the fill asks for. */
    static Step part(final byte[] content, final int from, final int to) {
        return (buffer, offset) -> {
            System.arraycopy(content, from, buffer, offset, to - from);
            return to - from;
        };
    }

    int fetches() {
        return this.fetches.get();
    }

    void onClose(final HookedIndex.Hook hook) {
        this.onClose = hook;
    }

    /** Returns once the fill has the step, and so has dealt with the one before. */
    void feed(final Step step) {
        try {
            this.steps.transfer(step);
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Leaves a step for whenever the fill gets to it. */
    void feedAhead(final Step step) {
        this.steps.add(step);
    }

    /** Sends a part of the content and returns once the fill has dealt with all of it. */
    void send(final byte[] content, final int from, final int to) {
        for (var start = from; start < to; start += CHUNK) {
            this.feed(part(content, start, Math.min(to, start + CHUNK)));
        }
        while (!this.steps.hasWaitingConsumer()) {
            Thread.onSpinWait();
        }
    }

    void send(final byte[] content) {
        this.send(content, 0, content.length);
    }

    void end() {
        this.feed((buffer, offset) -> -1);
    }

    @Override
    public UpstreamResponse fetch() {
        this.fetches.incrementAndGet();
        return new UpstreamResponse(this, this.length, Optional.empty(), this.advertised);
    }

    /** An interrupt ends the wait for a step as it ends a read of a real body. */
    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        try {
            return this.steps.take().read(buffer, offset);
        } catch (final InterruptedException e) {
            throw AdmissionGate.interrupted("Interrupted while reading", e);
        }
    }

    @Override
    public int read() {
        throw new UnsupportedOperationException("The fill reads into a buffer");
    }

    @Override
    public void close() throws IOException {
        this.onClose.run();
    }
}
