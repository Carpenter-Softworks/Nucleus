package de.vptr.nucleus.core.store;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import de.vptr.nucleus.core.digest.Digest;

/** A cache index that keeps the whole contract except durability. It orders by use, not at most once an hour. */
public final class InMemoryCacheIndex implements CacheIndex {

    /** In access order: finding or publishing an entry moves it to the end. Even a search changes the map. */
    private final Map<ResourceKey, CacheEntry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Digest, Long> blobs = new HashMap<>();
    private final Map<List<String>, Digest> firstUses = new HashMap<>();
    private boolean opened;

    @Override
    public synchronized Optional<CacheEntry> find(final ResourceKey key) {
        return Optional.ofNullable(this.entries.get(key));
    }

    @Override
    public synchronized Digest claimFirstUse(final ResourceKey key, final Digest sha256) {
        return this.firstUses.computeIfAbsent(List.of(key.repository(), key.path()), unclaimed -> sha256);
    }

    @Override
    public synchronized void publish(final ResourceKey key, final CacheEntry entry) {
        this.blobs.putIfAbsent(entry.sha256(), entry.size());
        this.entries.put(key, entry);
    }

    @Override
    public synchronized void forget(final ResourceKey key) {
        this.entries.remove(key);
    }

    @Override
    public synchronized SequencedMap<Digest, Long> contents(final Optional<String> repository) {
        final var contents = new LinkedHashMap<Digest, Long>();
        this.entries.entrySet().stream().filter(in(repository)).map(entry -> entry.getValue().sha256())
                .forEach(sha256 -> contents.putLast(sha256, this.blobs.get(sha256)));
        return contents;
    }

    @Override
    public synchronized void drop(final Optional<String> repository, final Set<Digest> contents) {
        this.entries.entrySet().removeIf(in(repository).and(entry -> contents.contains(entry.getValue().sha256())));
    }

    @Override
    public synchronized Set<Digest> collect() {
        final var referenced = this.contents(Optional.empty()).keySet();
        final var unreferenced = this.blobs.keySet().stream().filter(sha256 -> !referenced.contains(sha256))
                .collect(Collectors.toUnmodifiableSet());
        this.blobs.keySet().removeAll(unreferenced);
        return unreferenced;
    }

    @Override
    public synchronized boolean isBlank() {
        return !this.opened;
    }

    @Override
    public synchronized void recordOpening() {
        this.opened = true;
    }

    /** Removes the entry, as eviction does; the first use stays on record. */
    public synchronized void evict(final ResourceKey key) {
        this.entries.remove(key);
    }

    /** Moves the time the entry was fetched back, as if that much time had passed. */
    public synchronized void age(final ResourceKey key, final Duration age) {
        this.entries.computeIfPresent(key, (same, entry) -> new CacheEntry(entry.sha256(), entry.size(),
                entry.verification(), entry.contentType(), entry.fetchedAt().minus(age), entry.embedded()));
    }

    private static Predicate<Map.Entry<ResourceKey, CacheEntry>> in(final Optional<String> repository) {
        return entry -> repository.map(entry.getKey().repository()::equals).orElse(true);
    }
}
