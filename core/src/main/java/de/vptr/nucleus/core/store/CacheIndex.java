package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.util.Optional;

import de.vptr.nucleus.core.digest.Digest;

/**
 * The durable record of what is cached and of which bytes an immutable resource had first. Implementations are safe for
 * concurrent use, each method is atomic, and its effect is committed when it returns. A failure to read or write the
 * index throws {@link IOException}, and the effect may then be in place or not.
 */
public interface CacheIndex {

    /** Finds the entry published under exactly this key. It does not say whether the file still exists. */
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
}
