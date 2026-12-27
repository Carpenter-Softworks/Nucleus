package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;

import de.vptr.nucleus.core.digest.Digest;

/**
 * The durable record of what is cached and of which bytes an immutable resource had first. Implementations are safe for
 * concurrent use, each method is atomic, and its effect is committed when it returns. A failure to read or write the
 * index throws {@link IOException}, and the effect may then be in place or not.
 */
public interface CacheIndex {

    /**
     * Finds the entry published under exactly this key. It does not say whether the file still exists. It records the
     * access, at most once an hour; a failure to record it does not fail the search.
     */
    Optional<CacheEntry> find(ResourceKey key) throws IOException;

    /**
     * Records the digest as the first one seen for the key's repository and path, unless one is on record, and returns
     * the digest on record. A result equal to {@code sha256} means proceed, whether this call recorded it or an earlier
     * one did; any other result means the content changed and must be refused.
     *
     * <p>
     * The upstream is recorded for information and is not part of the history's key, and the history outlives the cache
     * entry and its file: neither eviction nor another upstream gives a path a new first use.
     */
    Digest claimFirstUse(ResourceKey key, Digest sha256) throws IOException;

    /** Records the entry under the key, replacing the previous one. The file must already be durable in its place. */
    void publish(ResourceKey key, CacheEntry entry) throws IOException;

    /**
     * Removes the entry under exactly this key, if there is one, and nothing else: the history stays, and content that
     * no entry refers to any more is left for {@link #collect}.
     */
    void forget(ResourceKey key) throws IOException;

    /**
     * The content that entries refer to, each digest once with its size, unused for longest first: of one repository,
     * or of all without one. The most recent use of any of those entries counts for the content, and a publication is a
     * use.
     */
    SequencedMap<Digest, Long> contents(Optional<String> repository) throws IOException;

    /** Removes the entries for these contents, in one repository or in all. The history stays. */
    void drop(Optional<String> repository, Set<Digest> contents) throws IOException;

    /**
     * Forgets all content no entry refers to and returns it, for the caller to delete the files. The caller must keep
     * publications out.
     */
    Set<Digest> collect() throws IOException;

    /** Whether no store was ever opened with this index: {@link #recordOpening} never took effect. */
    boolean isBlank() throws IOException;

    /** Records that a store was opened with this index, which stays. Only the first call changes anything. */
    void recordOpening() throws IOException;
}
