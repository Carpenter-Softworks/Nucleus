package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.RefusedContentException;

/**
 * The room that content takes in the store, and what removes it while nucleus runs. There is a tally for the whole
 * store and one for each repository with a quota. A running download is promised room at once and takes it as its bytes
 * arrive, and only that removes content for it. What is promised never passes a limit, so removing everything else
 * always suffices for it. What is stored is an upper bound, exact after each look into the index and only ever too high
 * in between, with the one exception that {@code collect} names.
 *
 * <p>
 * A read-write lock keeps removal from publication: otherwise content whose last entry is gone could be published again
 * while it is collected, and the new entry would point at a deleted file. A publication holds the shared side from
 * before the rename until its entry is committed and counted; removing rows and files holds the exclusive side, rows
 * first. Forgetting one entry holds the shared side too: between a collection and the look that follows it, the content
 * would leave the tallies while its file stays. Lock order: the read-write lock first, then the monitor, never the
 * other way.
 */
final class Space {

    private final CacheIndex index;
    private final FileOps files;
    private final Path blobs;
    private final long reserve;
    private final Tally total;
    private final Map<String, Tally> repositories = new HashMap<>();
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    /** Content whose file may be there without an entry, since a publication or a deletion did not complete. */
    private final Set<Digest> unsettled = ConcurrentHashMap.newKeySet();
    /** Guards the tallies and the reservations. */
    private final Object monitor = new Object();

    /** Measures what is stored. */
    Space(final CacheIndex index, final FileOps files, final Path blobs, final StoreLimits limits) throws IOException {
        this.index = index;
        this.files = files;
        this.blobs = blobs;
        this.reserve = limits.reserve();
        this.total = new Tally(Optional.empty(), limits.total());
        this.look(this.total);
        for (final var quota : limits.repositories().entrySet()) {
            final var tally = new Tally(Optional.of(quota.getKey()), quota.getValue());
            this.look(tally);
            this.repositories.put(quota.getKey(), tally);
        }
    }

    /** The shared side of the lock, for a publication or the forgetting of an entry to hold. */
    Lock publication() {
        return this.lock.readLock();
    }

    /** Says that a file is about to be there without an entry. The caller holds the shared side. */
    void publishing(final Digest sha256) {
        this.unsettled.add(sha256);
    }

    /** Says that the entry is committed. The caller has held the shared side since {@link #publishing}. */
    void published(final Digest sha256) {
        this.unsettled.remove(sha256);
    }

    /** Room for new content of the repository, none of it taken yet. */
    Reservation reservation(final String repository) {
        final var own = this.repositories.get(repository);
        // The repository first: what goes for its quota makes room in the whole store too.
        return new Reservation(own == null ? List.of(this.total) : List.of(own, this.total));
    }

    /** Sets what the tally has stored from the index, and returns that content, unused for longest first. */
    private SequencedMap<Digest, Long> look(final Tally tally) throws IOException {
        final var contents = this.index.contents(tally.repository);
        tally.stored = contents.values().stream().mapToLong(Long::longValue).sum();
        return contents;
    }

    /**
     * Removes unreferenced content and then, if the tally still lacks room, what was not used for longest, until a
     * tenth of its limit is free. The caller holds the exclusive side and the monitor.
     */
    private void makeRoom(final Tally tally, final long more) throws IOException {
        this.collect();
        final var contents = this.look(tally);
        final var room = tally.limit - tally.written - more;
        if (tally.stored > room) {
            final var target = Math.max(0, room - tally.limit / 10);
            final var oldest = contents.entrySet().iterator();
            final var victims = new HashSet<Digest>();
            var left = tally.stored;
            while (left > target) {
                final var victim = oldest.next();
                victims.add(victim.getKey());
                left -= victim.getValue();
            }
            try {
                this.index.drop(tally.repository, victims);
                this.collect();
            } catch (final IOException e) {
                // The index may have forgotten them: the next collection finds out which still have an entry.
                this.unsettled.addAll(victims);
                throw e;
            }
            // Only now: the bound must hold if the entries or the files stay.
            tally.stored = left;
        }
    }

    /**
     * Deletes the content that no entry refers to, and what is left of earlier failures. If a file cannot be deleted,
     * no room is made until it can be, since it still takes its own. Not covered: if the index forgets content and then
     * reports a failure, only what an eviction dropped is known. Other files stay, uncounted, until the next start. The
     * caller holds the exclusive side.
     */
    private void collect() throws IOException {
        if (!this.unsettled.isEmpty()) {
            // Published again since, or the commit that failed took effect.
            this.unsettled.removeAll(this.index.contents(Optional.empty()).keySet());
        }
        this.unsettled.addAll(this.index.collect());
        for (final var sha256 : this.unsettled) {
            this.files.delete(BlobStore.shard(this.blobs, sha256).resolve(sha256.hex()));
        }
        this.unsettled.clear();
    }

    /** What one limit covers. */
    private static final class Tally {

        private final Optional<String> repository;
        private final long limit;
        private long stored;
        private long promised;
        private long written;

        private Tally(final Optional<String> repository, final long limit) {
            this.repository = repository;
            this.limit = limit;
        }

        private boolean hasRoomFor(final long more) {
            return this.stored <= this.limit - this.written - more;
        }
    }

    /**
     * The room that one piece of content is promised and has taken while it arrives, settled by {@link #keep} or
     * {@link #giveBack}. It belongs to the one thread that writes the content.
     */
    final class Reservation {

        private final List<Tally> tallies;
        private long promised;
        private long written;

        private Reservation(final List<Tally> tallies) {
            this.tallies = tallies;
        }

        /**
         * Promises room for so many bytes in all, unless that much is promised already. This removes nothing.
         *
         * @throws StoreFullException
         *             if the running downloads or the disk leave no room
         * @throws RefusedContentException
         *             if the content is larger than a limit
         */
        void promise(final long size) throws IOException {
            // Without the monitor, which is held while content is removed: only this thread changes the promise.
            if (size <= this.promised) {
                return;
            }
            synchronized (Space.this.monitor) {
                final var more = size - this.promised;
                this.refuseWhatNoRemovalHelps(size, more);
                final var all = Space.this.total;
                // What the files can still grow by: the promised bytes not yet written, but no further than the limit,
                // from where on something goes for every byte. Below zero after the limit was lowered: making room
                // frees disk.
                this.refuseWhatTheDiskCannotHold(
                        Math.min(all.promised + more - all.written, all.limit - all.stored - all.written), more);
                this.tallies.forEach(tally -> tally.promised += more);
                this.promised = size;
            }
        }

        /**
         * Takes room for so many more bytes, before they are written. This removes other content if it has to, which
         * the caller waits for.
         *
         * @throws StoreFullException
         *             if the running downloads or the disk leave no room
         * @throws RefusedContentException
         *             if the content is larger than a limit
         * @throws IOException
         *             if removing content fails
         */
        void take(final long more) throws IOException {
            this.promise(this.written + more);
            synchronized (Space.this.monitor) {
                if (this.tallies.stream().allMatch(tally -> tally.hasRoomFor(more))) {
                    this.count(more);
                    return;
                }
            }
            final var exclusive = Space.this.lock.writeLock();
            exclusive.lock();
            try {
                synchronized (Space.this.monitor) {
                    for (final var tally : this.tallies) {
                        if (!tally.hasRoomFor(more)) {
                            Space.this.makeRoom(tally, more);
                        }
                    }
                    this.count(more);
                }
            } finally {
                exclusive.unlock();
            }
        }

        private void count(final long more) throws StoreFullException {
            // Again: what is stored was an upper bound when this was promised, and others use the disk too.
            this.refuseWhatTheDiskCannotHold(more, more);
            this.tallies.forEach(tally -> tally.written += more);
            this.written += more;
        }

        /** Both as differences, since a sum could wrap. */
        private void refuseWhatNoRemovalHelps(final long size, final long more) throws IOException {
            if (this.tallies.stream().anyMatch(tally -> size > tally.limit)) {
                throw new RefusedContentException("The content takes " + size + " bytes, more than a quota allows");
            }
            if (this.tallies.stream().anyMatch(tally -> more > tally.limit - tally.promised)) {
                throw new StoreFullException("Running downloads leave no room for " + more + " more bytes");
            }
        }

        private void refuseWhatTheDiskCannotHold(final long growth, final long more) throws StoreFullException {
            if (growth > Space.this.files.usableSpace(Space.this.blobs) - Space.this.reserve) {
                throw new StoreFullException("Taking " + more + " more bytes would leave less than "
                        + Space.this.reserve + " bytes of disk free");
            }
        }

        /** Counts what was written as stored from now on, and ends the promise. */
        void keep() {
            synchronized (Space.this.monitor) {
                this.tallies.forEach(tally -> tally.stored += this.written);
                this.giveBack();
            }
        }

        /** Gives back what is still promised and taken: nothing, once it was kept or given back. */
        void giveBack() {
            synchronized (Space.this.monitor) {
                this.tallies.forEach(tally -> {
                    tally.promised -= this.promised;
                    tally.written -= this.written;
                });
                this.promised = 0;
                this.written = 0;
            }
        }
    }
}
