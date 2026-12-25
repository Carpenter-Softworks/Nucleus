package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;

import de.vptr.nucleus.core.digest.Digest;

/** Real file operations and an index that share one record of their steps and let a test act before each. */
final class RecordingSteps extends FileOps implements CacheIndex {

    /** What a test does before a step; throwing makes the step fail without effect. */
    @FunctionalInterface
    interface Action {
        void before(String step) throws IOException;
    }

    private final Path root;
    private final CacheIndex index;
    private final Action action;
    private final List<String> steps = new ArrayList<>();

    RecordingSteps(final Path root, final CacheIndex index, final Action action) {
        this.root = root;
        this.index = index;
        this.action = action;
    }

    List<String> steps() {
        return List.copyOf(this.steps);
    }

    @Override
    void syncFile(final FileChannel channel) throws IOException {
        this.record("sync file of " + channel.size());
        super.syncFile(channel);
    }

    @Override
    void rename(final Path source, final Path target) throws IOException {
        this.record("rename to " + this.root.relativize(target));
        super.rename(source, target);
    }

    @Override
    void syncDirectory(final Path directory) throws IOException {
        this.record("sync directory /" + this.root.relativize(directory));
        super.syncDirectory(directory);
    }

    @Override
    void delete(final Path file) throws IOException {
        this.record("delete " + this.root.relativize(file));
        super.delete(file);
    }

    @Override
    public Optional<CacheEntry> find(final ResourceKey key) throws IOException {
        // Not one of the recorded steps: only an action that is meant to stop a search looks for it.
        this.action.before("find " + key.path());
        return this.index.find(key);
    }

    @Override
    public Digest claimFirstUse(final ResourceKey key, final Digest sha256) throws IOException {
        this.record("claim " + sha256);
        return this.index.claimFirstUse(key, sha256);
    }

    @Override
    public void publish(final ResourceKey key, final CacheEntry entry) throws IOException {
        this.record("commit " + entry.sha256());
        this.index.publish(key, entry);
    }

    @Override
    public void forget(final ResourceKey key) throws IOException {
        this.record("forget " + key.path());
        this.index.forget(key);
    }

    @Override
    public SequencedMap<Digest, Long> contents(final Optional<String> repository) throws IOException {
        return this.index.contents(repository);
    }

    @Override
    public void drop(final Optional<String> repository, final Set<Digest> contents) throws IOException {
        this.record("drop " + contents);
        this.index.drop(repository, contents);
    }

    @Override
    public Set<Digest> collect() throws IOException {
        this.record("collect");
        return this.index.collect();
    }

    @Override
    public boolean isBlank() throws IOException {
        return this.index.isBlank();
    }

    @Override
    public void recordOpening() throws IOException {
        this.record("record opening");
        this.index.recordOpening();
    }

    private void record(final String step) throws IOException {
        this.steps.add(step);
        this.action.before(step);
    }
}
