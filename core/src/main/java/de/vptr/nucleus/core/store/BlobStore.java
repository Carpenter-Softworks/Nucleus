package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;

/**
 * Cached content on disk, one file per distinct content however many resources share it. A complete file is
 * {@code blobs/<first two hex digits>/<sha256>}; content still arriving is {@code staging/<random UUID>}. Safe for
 * concurrent use.
 *
 * <p>
 * The store keeps to its {@link StoreLimits}: when new content does not fit, it deletes the blobs that no entry refers
 * to, and then what was not used for longest. A failed publication deletes no blob, because another resource may refer
 * to it. A crash can leave files in {@code staging}; a crash, a failed publication, replaced content or a forgotten
 * entry leaves a blob without an index entry. Opening the store removes both, and the entries whose file is missing or
 * of another size. One process at a time may use a store directory and its index.
 *
 * <p>
 * {@link #find}, {@link #stage} and {@link StagedBlob#publish} apply the {@link DenyRules}. They remove nothing that is
 * stored.
 */
public final class BlobStore {

    private static final int SHARDS = 256;

    private final Path staging;
    private final Path blobs;
    private final CacheIndex index;
    private final FileOps files;
    private final Space space;
    private final Recovered recovered;
    private final DenyRules rules;

    private BlobStore(final Path staging, final Path blobs, final CacheIndex index, final FileOps files,
            final Space space, final Recovered recovered, final DenyRules rules) {
        this.staging = staging;
        this.blobs = blobs;
        this.index = index;
        this.files = files;
        this.space = space;
        this.recovered = recovered;
        this.rules = rules;
    }

    /**
     * Opens the store under a directory, removing what a crash left behind and then creating what is missing. The
     * directory itself has to exist, and a refused start leaves it as it was. Both subdirectories must be on one file
     * system.
     *
     * @throws IOException
     *             also if the index lists content and none of it is intact in the directory, or the directory holds
     *             content and no store was ever opened with the index; nothing is removed then
     */
    public static BlobStore open(final Path root, final CacheIndex index, final StoreLimits limits,
            final DenyRules rules) throws IOException {
        return open(root, index, limits, rules, new FileOps());
    }

    static BlobStore open(final Path root, final CacheIndex index, final StoreLimits limits, final DenyRules rules,
            final FileOps files) throws IOException {
        final var staging = root.resolve("staging");
        final var blobs = root.resolve("blobs");
        // Recovery first: nothing is created before it can refuse, and the room that is taken is measured from what
        // it leaves.
        final var recovered = Recovery.run(staging, blobs, index, files);
        Files.createDirectories(staging);
        for (final var shard : shards(blobs)) {
            Files.createDirectories(shard);
        }
        files.syncDirectory(blobs);
        files.syncDirectory(root);
        final var space = new Space(index, files, blobs, limits);
        // Last, so that after a refused or failed start the database still counts as one that never saw a store.
        index.recordOpening();
        return new BlobStore(staging, blobs, index, files, space, recovered, rules);
    }

    /** What opening the store removed. */
    public Recovered recovered() {
        return this.recovered;
    }

    /**
     * Finds the content published under exactly the resource's key. The result is empty, so that the content is fetched
     * again, if its file is missing or not of the recorded size, or if it was verified to a lower level than the
     * resource's minimum: a minimum that was raised applies to what is already stored. Content that is no longer
     * current is found all the same, and {@link StoredBlob#currency} says so.
     *
     * <p>
     * Content of which a rule names one of the {@link CacheEntry#digests() digests} is found too if it can change, as
     * {@link Freshness.Currency#DENIED}.
     *
     * @throws DeniedException
     *             if a rule covers the resource's path, before the index is read, or names one of the digests of
     *             content that is stored for an immutable resource
     * @throws IOException
     *             if the index cannot be read, or the file cannot be looked at for another reason than that it is
     *             missing
     */
    public Optional<StoredBlob> find(final Resource resource) throws IOException {
        this.rules.check(resource.key());
        final var found = this.index.find(resource.key());
        // Before its level or file: fetching it again would bring the same bytes.
        if (resource.immutable() && found.isPresent()) {
            this.rules.check(found.get().digests());
        }
        final var stored = found.filter(entry -> entry.verification().compareTo(resource.minimum()) >= 0)
                .map(entry -> new StoredBlob(entry, shard(this.blobs, entry.sha256()).resolve(entry.sha256().hex()),
                        this.currency(resource, entry)));
        return stored.isPresent() && isWhole(stored.get()) ? stored : Optional.empty();
    }

    /**
     * The refusal of a copy that {@link #find} gave as {@link Freshness.Currency#DENIED}, naming the digest rule that
     * matched it.
     */
    public DeniedException denial(final StoredBlob denied) {
        return new DeniedException(this.rules.ruleFor(denied.entry().digests()).orElseThrow());
    }

    /**
     * Removes the entry under exactly this key, so that the resource is fetched anew. The history of first uses stays.
     * So does the file, which keeps its room until the store next makes some or is opened again, and then goes unless
     * another entry refers to it.
     *
     * @throws IOException
     *             if the index cannot be written; the entry may then be there or not
     */
    public void forget(final ResourceKey key) throws IOException {
        // Not while room is made: the content could drop out of the count with its file still there.
        final var shared = this.space.publication();
        shared.lock();
        try {
            this.index.forget(key);
        } finally {
            shared.unlock();
        }
    }

    /**
     * Starts a new piece of content for the resource, to be checked against the digests its upstream advertised.
     *
     * @param embedded
     *            the SHA-256 of other content that the content carries inside itself, see {@link CacheEntry#embedded}
     *
     * @throws UntrustedContentException
     *             if those digests cannot reach the resource's minimum level; no file is created then
     * @throws DeniedException
     *             if a rule covers the resource's path or names the embedded digest, or SHA-256 digests were advertised
     *             and rules name all of them, which are alternatives; no file is created then.
     *             {@link StagedBlob#publish} checks the content's own digest
     */
    public StagedBlob stage(final Resource resource, final Set<Digest> advertised, final Optional<Digest> embedded)
            throws IOException {
        this.rules.check(resource.key());
        this.rules.check(embedded.stream().collect(Collectors.toSet()));
        final var alternatives = advertised.stream().filter(digest -> digest.algorithm() == DigestAlgorithm.SHA256)
                .collect(Collectors.toSet());
        // Else the content can still be one that no rule names, which shows at its publication.
        if (this.rules.digests().containsAll(alternatives)) {
            this.rules.check(alternatives);
        }
        final var staged = this.staging.resolve(UUID.randomUUID().toString());
        return new StagedBlob(this.index, this.files, this.blobs, staged, resource, advertised, embedded, this.space,
                this.rules);
    }

    private Freshness.Currency currency(final Resource resource, final CacheEntry entry) {
        return this.rules.ruleFor(entry.digests()).isPresent() ? Freshness.Currency.DENIED : byAge(resource, entry);
    }

    private static Freshness.Currency byAge(final Resource resource, final CacheEntry entry) {
        return resource.freshness().map(freshness -> freshness.at(entry.fetchedAt(), Instant.now()))
                .orElse(Freshness.Currency.CURRENT);
    }

    /** Whether the file is there with the recorded size. */
    private static boolean isWhole(final StoredBlob blob) throws IOException {
        try {
            return Files.size(blob.file()) == blob.entry().size();
        } catch (final NoSuchFileException e) {
            return false;
        }
    }

    /** All the directories that hold blobs. */
    static List<Path> shards(final Path blobs) {
        return IntStream.range(0, SHARDS).mapToObj(shard -> blobs.resolve(HexFormat.of().toHexDigits((byte) shard)))
                .toList();
    }

    /** The directory holding the blob with this digest. */
    static Path shard(final Path blobs, final Digest sha256) {
        return blobs.resolve(sha256.hex().substring(0, 2));
    }
}
