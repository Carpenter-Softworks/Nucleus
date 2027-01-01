package de.vptr.nucleus.core.store;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Digester;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;

/**
 * Content on its way into the {@link BlobStore}: written, then published once, then closed. {@link #openReader} and
 * {@link #size} may be called from any thread; everything else belongs to the one thread that writes.
 *
 * <p>
 * Room in the store is promised to the content, all at once with {@link #expect} or else with each {@link #write}, and
 * taken as the bytes are written, which removes other content if it has to. Closing content that was not published
 * gives the room back, unless its file cannot be deleted.
 *
 * <p>
 * The content ends with {@link #publish}, {@link #close} or a failed {@link #expect} or {@link #write}. A call of
 * {@code expect}, {@code write} or {@code publish} after that throws {@link IllegalStateException}.
 */
public final class StagedBlob implements Closeable {

    private final CacheIndex index;
    private final FileOps files;
    private final Path blobs;
    private final Path staged;
    private final Resource resource;
    private final Optional<Digest> embedded;
    private final Verification verification;
    private final Digester digester;
    private final Space space;
    private final DenyRules rules;
    private final boolean mayBeDenied;
    private final Space.Reservation reservation;
    private final FileChannel channel;
    private final AtomicLong size = new AtomicLong();
    private final AtomicBoolean ended = new AtomicBoolean();
    /** Where the content is now: the staged file or, once renamed, the blob. */
    private Path file;

    StagedBlob(final CacheIndex index, final FileOps files, final Path blobs, final Path staged,
            final Resource resource, final Set<Digest> advertised, final Optional<Digest> embedded, final Space space,
            final DenyRules rules) throws IOException {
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
        this.embedded = embedded;
        this.digester = new Digester(advertised);
        this.space = space;
        this.rules = rules;
        this.mayBeDenied = rules.ruleFor(advertised).isPresent();
        this.reservation = space.reservation(resource.key().repository());
        this.file = staged;
        this.channel = FileChannel.open(staged, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    /**
     * Whether a rule names one of the digests advertised, which are alternatives. The content is then shown to nobody
     * before {@link #publish} has returned.
     */
    public boolean mayBeDenied() {
        return this.mayBeDenied;
    }

    /**
     * Promises room for all of the content before it arrives, so that content which cannot fit fails at once. Nothing
     * is removed for it: that happens as the bytes are written.
     *
     * @param length
     *            the content's length, or 0 if nobody knows it
     * @throws StoreFullException
     *             if there is no room now
     * @throws IOException
     *             if the content is larger than a limit
     */
    public void expect(final long length) throws IOException {
        this.end();
        this.reservation.promise(length);
        this.ended.set(false);
    }

    /**
     * Appends the next bytes of the content, after taking room for them. This removes other content if it has to, which
     * the caller waits for.
     *
     * @throws StoreFullException
     *             if there is no room now
     * @throws IOException
     *             if the content is larger than a limit, or making room or writing fails
     */
    public void write(final byte[] buffer, final int offset, final int length) throws IOException {
        final var source = ByteBuffer.wrap(buffer, offset, length);
        this.end();
        this.reservation.take(length);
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
     * @throws DeniedException
     *             if a rule names the content's digest, which then claims no first use
     */
    public StoredBlob publish(final Optional<String> contentType) throws IOException {
        this.end();
        final var sha256 = this.digester.verify();
        this.rules.check(Set.of(sha256));
        final var key = this.resource.key();
        final var recorded = this.resource.immutable() ? this.index.claimFirstUse(key, sha256) : sha256;
        if (!recorded.equals(sha256)) {
            throw new UntrustedContentException("The content on record is " + recorded + ", but " + sha256
                    + " was now offered, for an immutable resource");
        }
        this.files.syncFile(this.channel);
        final var shard = BlobStore.shard(this.blobs, sha256);
        final var blob = shard.resolve(sha256.hex());
        final var entry =
                new CacheEntry(sha256, this.size.get(), this.verification, contentType, Instant.now(), this.embedded);
        // Until the entry is committed, or removal could take the blob for one that nothing refers to.
        final var publication = this.space.publication();
        publication.lock();
        try {
            this.space.publishing(sha256);
            this.moveTo(blob);
            this.files.syncDirectory(shard);
            this.index.publish(key, entry);
            this.space.published(sha256);
        } finally {
            // After a failure too: the content may or may not be there. Before the release, so that removal never sees
            // the entry without its count.
            this.reservation.keep();
            publication.unlock();
        }
        return new StoredBlob(entry, blob, Freshness.Currency.CURRENT);
    }

    /**
     * Ends writing and deletes the content unless it reached the blob directory. Closing again after that has no
     * effect.
     */
    @Override
    public void close() throws IOException {
        this.ended.set(true);
        try (this.channel) {
            Files.deleteIfExists(this.staged);
            // Not in a finally: a file that cannot be deleted keeps all that was promised to it, until the next start.
            this.reservation.giveBack();
        }
    }

    /** Excludes {@link #openReader}, which would otherwise look for the staged file after it moved. */
    private synchronized void moveTo(final Path blob) throws IOException {
        this.files.rename(this.staged, blob);
        this.file = blob;
    }

    /** Ends the content; {@link #expect} and {@link #write} take this back when they complete. */
    private void end() {
        if (this.ended.getAndSet(true)) {
            throw new IllegalStateException(
                    "The content was already published or closed, or taking room or a write failed");
        }
    }
}
