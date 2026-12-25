package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/**
 * Removes what a crash, a failed publication or damage left behind, before anyone uses the store. Entries go before
 * files, as everywhere in the store, so that no entry points at a file that nucleus removed: a crash during this leaves
 * files without an entry, which the next start deletes.
 *
 * <p>
 * Only regular files with a name that the store gives, in the place where it gives it, are counted or deleted; anything
 * else stays, so that a wrong directory does not lose what somebody else put there. A link in the place of a file is
 * left alone; {@code staging}, {@code blobs} and the directories in it may be links, which are followed.
 */
final class Recovery {

    private static final Pattern STAGED_NAME =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern BLOB_NAME = Pattern.compile("[0-9a-f]{64}");

    private Recovery() {
    }

    /**
     * Brings the index and the files in line with each other.
     *
     * @throws IOException
     *             if they do not belong together, in which case nothing was removed, or if reading or removing fails
     */
    static Recovered run(final Path staging, final Path blobs, final CacheIndex index, final FileOps files)
            throws IOException {
        final var listed = index.contents(Optional.empty());
        final var found = blobSizes(blobs);
        final var damaged =
                listed.entrySet().stream().filter(content -> !content.getValue().equals(found.get(content.getKey())))
                        .map(Map.Entry::getKey).collect(Collectors.toUnmodifiableSet());
        // Before anything is removed: what looks like garbage may be all there is.
        refuseWhatDoesNotBelongTogether(!listed.isEmpty() && damaged.size() == listed.size(), !found.isEmpty(), index);
        if (!damaged.isEmpty()) {
            index.drop(Optional.empty(), damaged);
        }
        var unreferenced = 0;
        for (final var sha256 : found.keySet()) {
            final var unlisted = !listed.containsKey(sha256);
            if (unlisted || damaged.contains(sha256)) {
                files.delete(BlobStore.shard(blobs, sha256).resolve(sha256.hex()));
                unreferenced += unlisted ? 1 : 0;
            }
        }
        final var temporary = sizes(staging, STAGED_NAME).keySet();
        for (final var name : temporary) {
            files.delete(staging.resolve(name));
        }
        index.collect();
        return new Recovered(temporary.size(), unreferenced, damaged.size());
    }

    private static void refuseWhatDoesNotBelongTogether(final boolean noneIntact, final boolean files,
            final CacheIndex index) throws IOException {
        if (noneIntact) {
            throw new IOException("The cache index lists content, but none of it is intact in the store directory. "
                    + "Is its volume mounted? See \"Starting with an empty store\" in docs/operations.md");
        }
        if (files && index.isBlank()) {
            throw new IOException("The store directory holds content, but no store was ever opened with this database, "
                    + "so the first-use history may be lost. "
                    + "See \"Starting with an empty database\" in docs/operations.md");
        }
    }

    /** The blob files, each in the directory that its name belongs to. */
    private static Map<Digest, Long> blobSizes(final Path blobs) throws IOException {
        final var found = new HashMap<Digest, Long>();
        for (final var shard : BlobStore.shards(blobs)) {
            for (final var file : sizes(shard, BLOB_NAME).entrySet()) {
                final var sha256 = new Digest(DigestAlgorithm.SHA256, file.getKey());
                if (BlobStore.shard(blobs, sha256).equals(shard)) {
                    found.put(sha256, file.getValue());
                }
            }
        }
        return found;
    }

    /**
     * The sizes of the regular files directly in the directory whose whole name matches. A directory that is certainly
     * not there holds none.
     */
    private static Map<String, Long> sizes(final Path directory, final Pattern name) throws IOException {
        final var sizes = new HashMap<String, Long>();
        if (Files.notExists(directory)) {
            return sizes;
        }
        try (var entries = Files.newDirectoryStream(directory)) {
            for (final var entry : entries) {
                final var file = Objects.toString(entry.getFileName());
                if (name.matcher(file).matches()) {
                    final var attributes =
                            Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isRegularFile()) {
                        sizes.put(file, attributes.size());
                    }
                }
            }
        }
        return sizes;
    }
}
