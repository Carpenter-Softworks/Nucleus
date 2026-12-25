package de.vptr.nucleus.core.store;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Digester;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;

/**
 * Content on its way into the {@link BlobStore}: written, then published once, then closed. {@link #openReader} and
 * {@link #size} may be called from any thread; everything else belongs to the one thread that writes.
 *
 * <p>
 * The content ends with {@link #publish}, {@link #close} or a failed {@link #write}. A write or publish after that
 * throws {@link IllegalStateException}.
 */
public final class StagedBlob implements Closeable {

    private final CacheIndex index;
    private final FileOps files;
    private final Path blobs;
    private final Path staged;
    private final Resource resource;
    private final Verification verification;
    private final Digester digester;
    private final FileChannel channel;
    private final AtomicLong size = new AtomicLong();
    private final AtomicBoolean ended = new AtomicBoolean();
    /** Where the content is now: the staged file or, once renamed, the blob. */
    private Path file;

    StagedBlob(final CacheIndex index, final FileOps files, final Path blobs, final Path staged,
            final Resource resource, final Set<Digest> advertised) throws IOException {
        this.verification = Verification.of(advertised);
        if (this.verification.compareTo(resource.minimum()) < 0) {
            throw new UntrustedContentException("The content must be " + resource.minimum() + " but would be "
                    + this.verification + ", going by the digests advertised, " + advertised);
        }
        this.index = index;
        this.files = files;
        this.blobs = blobs;
        this.staged = staged;
        this.resource = resource;
        this.digester = new Digester(advertised);
        this.file = staged;
        this.channel = FileChannel.open(staged, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    /** Appends the next bytes of the content. */
    public void write(final byte[] buffer, final int offset, final int length) throws IOException {
        final var source = ByteBuffer.wrap(buffer, offset, length);
        this.end();
        while (source.hasRemaining()) {
            this.channel.write(source);
        }
        this.digester.update(buffer, offset, length);
        this.size.addAndGet(length);
        this.ended.set(false);
    }

    /** The number of bytes written so far, all of which a reader can read. */
    public long size() {
        return this.size.get();
    }

    /**
     * Opens the content for reading, before, during or after {@link #publish}. Each call gives a channel of its own,
     * for the caller to close, that keeps working when the content is published or this object is closed. Content
     * closed before it reached the blob directory can no longer be opened.
     *
     * <p>
     * The bytes are unverified, and refused content stays readable until {@link #close}: whoever passes them on has to
     * hold back the last ones until {@link #publish} has returned without an exception.
     */
    public synchronized FileChannel openReader() throws IOException {
        return FileChannel.open(this.file, StandardOpenOption.READ);
    }

    /**
     * Verifies the content and makes it the resource's cached content. The steps run in an order that keeps a crash
     * between any two harmless: record the first use, make the file durable, rename it into place, make the rename
     * durable, commit the index entry. So an entry never refers to a file that a crash can lose, and refused content
     * never reaches the blob directory.
     *
     * <p>
     * The caller must have written all of the content: without an advertised digest a truncated download is accepted,
     * and for an immutable resource it stays on record.
     *
     * @param contentType
     *            the media type to record in the entry, see {@link CacheEntry}
     * @throws UntrustedContentException
     *             if the content does not match an advertised digest, or the resource is immutable and had other
     *             content before
     */
    public StoredBlob publish(final Optional<String> contentType) throws IOException {
        this.end();
        final var sha256 = this.digester.verify();
        final var key = this.resource.key();
        final var recorded = this.resource.immutable() ? this.index.claimFirstUse(key, sha256) : sha256;
        if (!recorded.equals(sha256)) {
            throw new UntrustedContentException("The content on record is " + recorded + ", but " + sha256
                    + " was now offered, for an immutable resource");
        }
        this.files.syncFile(this.channel);
        final var shard = BlobStore.shard(this.blobs, sha256);
        final var blob = shard.resolve(sha256.hex());
        this.moveTo(blob);
        this.files.syncDirectory(shard);
        final var entry = new CacheEntry(sha256, this.size.get(), this.verification, contentType);
        this.index.publish(key, entry);
        return new StoredBlob(entry, blob);
    }

    /** Ends writing and deletes the content unless it reached the blob directory. Closing again has no effect. */
    @Override
    public void close() throws IOException {
        this.ended.set(true);
        try (this.channel) {
            Files.deleteIfExists(this.staged);
        }
    }

    /** Excludes {@link #openReader}, which would otherwise look for the staged file after it moved. */
    private synchronized void moveTo(final Path blob) throws IOException {
        this.files.rename(this.staged, blob);
        this.file = blob;
    }

    /** Ends the content; {@link #write} takes this back when it completes. */
    private void end() {
        if (this.ended.getAndSet(true)) {
            throw new IllegalStateException("The content was already published or closed, or a write failed");
        }
    }
}
