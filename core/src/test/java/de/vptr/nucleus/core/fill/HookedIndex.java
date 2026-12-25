package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.ResourceKey;

/** An index that lets a test act at the points where a request or a fill passes through it. */
final class HookedIndex implements CacheIndex {

    /** What a test does at such a point; throwing makes the index fail. */
    @FunctionalInterface
    interface Hook {
        void run() throws IOException;
    }

    private static final Hook NOTHING = () -> {
    };

    private final InMemoryCacheIndex index = new InMemoryCacheIndex();
    private volatile Hook afterFind = NOTHING;
    private volatile Hook beforePublish = NOTHING;
    private volatile Hook afterPublish = NOTHING;
    private volatile Hook beforeForget = NOTHING;

    /** Acts once, after the next search of the index and before its result is used. */
    void afterNextFind(final Hook hook) {
        this.afterFind = () -> {
            this.afterFind = NOTHING;
            hook.run();
        };
    }

    void beforePublish(final Hook hook) {
        this.beforePublish = hook;
    }

    void afterPublish(final Hook hook) {
        this.afterPublish = hook;
    }

    void beforeForget(final Hook hook) {
        this.beforeForget = hook;
    }

    /** Moves the time the entry was fetched back, as if that much time had passed. */
    void age(final ResourceKey key, final Duration age) {
        this.index.age(key, age);
    }

    void evict(final ResourceKey key) {
        this.index.evict(key);
    }

    @Override
    public Optional<CacheEntry> find(final ResourceKey key) throws IOException {
        final var found = this.index.find(key);
        this.afterFind.run();
        return found;
    }

    @Override
    public Digest claimFirstUse(final ResourceKey key, final Digest sha256) {
        return this.index.claimFirstUse(key, sha256);
    }

    @Override
    public void publish(final ResourceKey key, final CacheEntry entry) throws IOException {
        this.beforePublish.run();
        this.index.publish(key, entry);
        this.afterPublish.run();
    }

    @Override
    public void forget(final ResourceKey key) throws IOException {
        this.beforeForget.run();
        this.index.forget(key);
    }

    @Override
    public SequencedMap<Digest, Long> contents(final Optional<String> repository) {
        return this.index.contents(repository);
    }

    @Override
    public void drop(final Optional<String> repository, final Set<Digest> contents) {
        this.index.drop(repository, contents);
    }

    @Override
    public Set<Digest> collect() {
        return this.index.collect();
    }

    @Override
    public boolean isBlank() {
        return this.index.isBlank();
    }

    @Override
    public void recordOpening() {
        this.index.recordOpening();
    }
}
