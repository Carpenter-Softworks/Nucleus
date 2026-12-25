package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.UntrustedContentException;

/**
 * Cached content on disk, one file per distinct content however many resources share it. A complete file is
 * {@code blobs/<first two hex digits>/<sha256>}; content still arriving is {@code tmp/<random UUID>}. Safe for
 * concurrent use.
 *
 * <p>
 * The store keeps to its {@link StoreLimits}: when new content does not fit, it deletes the blobs that no entry refers
 * to, and then what was not used for longest. A failed publication deletes no blob, because another resource may refer
 * to it. A crash can leave files in {@code tmp}; a crash, a failed publication or replaced content leaves a blob
 * without an index entry. Files in {@code tmp}, and blobs that the index does not know, stay until recovery (#6)
 * handles them.
 */
public final class BlobStore {

    private static final int SHARDS = 256;

    private final Path staging;
    private final Path blobs;
    private final CacheIndex index;
    private final FileOps files;
    private final Space space;

    private BlobStore(final Path staging, final Path blobs, final CacheIndex index, final FileOps files,
            final Space space) {
        this.staging = staging;
        this.blobs = blobs;
        this.index = index;
        this.files = files;
        this.space = space;
    }

    /** Opens the store under a directory, creating what is missing. Both subdirectories must be on one file system. */
    public static BlobStore open(final Path root, final CacheIndex index, final StoreLimits limits) throws IOException {
        return open(root, index, limits, new FileOps());
    }

    static BlobStore open(final Path root, final CacheIndex index, final StoreLimits limits, final FileOps files)
            throws IOException {
        final var staging = root.resolve("tmp");
        final var blobs = root.resolve("blobs");
        Files.createDirectories(staging);
        for (var shard = 0; shard < SHARDS; shard++) {
            Files.createDirectories(blobs.resolve(HexFormat.of().toHexDigits((byte) shard)));
        }
        files.syncDirectory(blobs);
        files.syncDirectory(root);
        return new BlobStore(staging, blobs, index, files, new Space(index, files, blobs, limits));
    }

    /**
     * Finds the content published under exactly the resource's key. The result is empty, so that the content is fetched
     * again, if its file is missing or if it was verified to a lower level than the resource's minimum: a minimum that
     * was raised applies to what is already stored.
     */
    public Optional<StoredBlob> find(final Resource resource) throws IOException {
        return this.index.find(resource.key()).filter(entry -> entry.verification().compareTo(resource.minimum()) >= 0)
                .map(entry -> new StoredBlob(entry, shard(this.blobs, entry.sha256()).resolve(entry.sha256().hex())))
                .filter(blob -> Files.exists(blob.file()));
    }

    /**
     * Starts a new piece of content for the resource, to be checked against the digests its upstream advertised.
     *
     * @throws UntrustedContentException
     *             if those digests cannot reach the resource's minimum level; no file is created then
     */
    public StagedBlob stage(final Resource resource, final Set<Digest> advertised) throws IOException {
        final var staged = this.staging.resolve(UUID.randomUUID().toString());
        return new StagedBlob(this.index, this.files, this.blobs, staged, resource, advertised, this.space);
    }

    /** The directory holding the blob with this digest. */
    static Path shard(final Path blobs, final Digest sha256) {
        return blobs.resolve(sha256.hex().substring(0, 2));
    }
}
