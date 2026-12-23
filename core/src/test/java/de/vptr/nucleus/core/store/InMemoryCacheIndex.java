package de.vptr.nucleus.core.store;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import de.vptr.nucleus.core.digest.Digest;

/** A cache index that keeps the whole contract except durability. */
public final class InMemoryCacheIndex implements CacheIndex {

    private final Map<ResourceKey, CacheEntry> entries = new ConcurrentHashMap<>();
    private final Map<List<String>, Digest> firstUses = new ConcurrentHashMap<>();

    @Override
    public Optional<CacheEntry> find(final ResourceKey key) {
        return Optional.ofNullable(this.entries.get(key));
    }

    @Override
    public Digest claimFirstUse(final ResourceKey key, final Digest sha256) {
        return this.firstUses.computeIfAbsent(List.of(key.repository(), key.path()), unclaimed -> sha256);
    }

    @Override
    public void publish(final ResourceKey key, final CacheEntry entry) {
        this.entries.put(key, entry);
    }

    /** Removes the entry, as eviction will; the first use stays on record. */
    public void evict(final ResourceKey key) {
        this.entries.remove(key);
    }
}
