package de.vptr.nucleus.core.nvd;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipException;

import de.vptr.nucleus.core.digest.Digester;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.parse.GzipUnpacker;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

/**
 * A packed feed on its way from an upstream, checked against its {@code .meta} as it is read. The bytes are passed on
 * as they come. A read throws as soon as the unpacker refuses the GZIP or the feed is longer than its {@code .meta}
 * names. The read that finds the end of the stream throws if the GZIP is cut off, the feed has another length or its
 * unpacked bytes have another hash.
 */
final class FeedBody extends InputStream {

    private final InputStream packed;
    private final FeedMeta expected;
    private final String host;
    private final Digester digester;
    private final GzipUnpacker unpacker;
    private long count;
    private boolean passed;
    /** Why the feed was refused, thrown by every later read. */
    private Optional<IOException> refusal = Optional.empty();

    /** Takes the upstream's body, what to check it against, and the mirror's host for messages. */
    FeedBody(final InputStream packed, final FeedMeta expected, final String host) {
        this.packed = packed;
        this.expected = expected;
        this.host = host;
        this.digester = new Digester(Set.of(expected.sha256()));
        this.unpacker = new GzipUnpacker(this.digester::update);
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        if (this.refusal.isPresent()) {
            throw this.refusal.get();
        }
        if (this.passed) {
            return -1;
        }
        final var read = this.packed.read(buffer, offset, length);
        if (read < 0) {
            this.check();
        } else {
            this.count += read;
            if (this.count > this.expected.gzSize()) {
                throw this.otherLength();
            }
            this.verified(() -> this.unpacker.write(buffer, offset, read));
        }
        return read;
    }

    @Override
    public int read() throws IOException {
        final var one = new byte[1];
        return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    /** Never reads, so that a body nobody wants costs nothing more. */
    @Override
    public void close() throws IOException {
        this.unpacker.close();
        this.packed.close();
    }

    /** Keeps the verdict for later reads, and returns it. */
    private IOException refuse(final IOException reason) {
        this.refusal = Optional.of(reason);
        return reason;
    }

    private void check() throws IOException {
        this.verified(this.unpacker::finish);
        if (this.count != this.expected.gzSize()) {
            throw this.otherLength();
        }
        this.verified(this.digester::verify);
        this.passed = true;
    }

    private IOException otherLength() {
        return this.refuse(new IOException(this.host + ": a feed of another length than its .meta names"));
    }

    /** Runs a step of the unpacker or the digester, and names the mirror in what it refuses. */
    @SuppressWarnings("PMD.PreserveStackTrace") // its text is in the message, and the log would print it twice
    private void verified(final Step step) throws IOException {
        try {
            step.run();
        } catch (final ZipException e) {
            final var damage = new UntrustedContentException(this.host + ": a damaged GZIP");
            damage.initCause(e);
            throw this.refuse(damage);
        } catch (final UntrustedContentException e) {
            throw this.refuse(new UntrustedContentException(this.host + ": " + e.getMessage()));
        } catch (final RefusedDocumentException e) {
            throw this.refuse(new IOException(this.host + ": a GZIP that was refused", e));
        }
    }

    @FunctionalInterface
    private interface Step {
        void run() throws IOException;
    }
}
