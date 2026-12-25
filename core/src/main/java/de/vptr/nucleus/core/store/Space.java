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

/**
 * The room that content takes in the store, and what removes it while nucleus runs. There is a tally for the whole
 * store and one for each repository with a quota: what running downloads have taken is arriving, and what is stored is
 * an upper bound, exact after each look into the index and only ever too high in between.
 *
 * <p>
 * A read-write lock keeps removal from publication: otherwise content whose last entry is gone could be published again
 * while it is collected, and the new entry would point at a deleted file. A publication holds the shared side from
 * before the rename until its entry is committed; removing rows and files holds the exclusive side, rows first. Lock
 * order: the monitor first, then the exclusive side. So whoever holds the shared side must not take the monitor:
 * {@link Reservation#keep} and {@link Reservation#giveBack} are called only after that side is released.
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

    /** The shared side of the lock, for a publication to hold. */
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
     * tenth of its limit is free.
     */
    private void makeRoom(final Tally tally, final long more) throws IOException {
        final var exclusive = this.lock.writeLock();
        exclusive.lock();
        try {
            this.collect();
            final var contents = this.look(tally);
            final var room = tally.limit - tally.arriving - more;
            if (tally.stored > room) {
                final var target = Math.min(room, tally.limit - tally.limit / 10);
                final var oldest = contents.entrySet().iterator();
                final var victims = new HashSet<Digest>();
                var left = tally.stored;
                while (left > target) {
                    final var victim = oldest.next();
                    victims.add(victim.getKey());
                    left -= victim.getValue();
                }
                this.index.drop(tally.repository, victims);
                this.collect();
                // Only now: the bound must hold if the entries or the files stay.
                tally.stored = left;
            }
        } finally {
            exclusive.unlock();
        }
    }

    /**
     * Deletes the content that no entry refers to, and what is left of earlier failures. If a file cannot be deleted,
     * no room is made until it can be, since it still takes its own. Not covered: if the index forgets content and then
     * reports a failure, nobody knows which files it was, and they stay, uncounted, until the next start. The caller
     * holds the exclusive side.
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
        private long arriving;

        private Tally(final Optional<String> repository, final long limit) {
            this.repository = repository;
            this.limit = limit;
        }
    }

    /**
     * The room that one piece of content has taken while it arrives, settled by {@link #keep} or {@link #giveBack}. It
     * belongs to the one thread that writes the content.
     */
    final class Reservation {

        private final List<Tally> tallies;
        private long taken;

        private Reservation(final List<Tally> tallies) {
            this.tallies = tallies;
        }

        /**
         * Takes room for so many bytes in all, unless that much is taken already. This removes other content if it has
         * to, which the caller waits for.
         *
         * @throws StoreFullException
         *             if the running downloads or the disk leave no room
         * @throws IOException
         *             if the content is larger than a limit, or removing content fails
         */
        void require(final long size) throws IOException {
            // Without the monitor, so that content which has its room does not wait while another's removes content.
            if (size <= this.taken) {
                return;
            }
            synchronized (Space.this.monitor) {
                final var more = size - this.taken;
                this.refuseWhatNoRemovalHelps(size, more);
                for (final var tally : this.tallies) {
                    if (tally.stored > tally.limit - tally.arriving - more) {
                        Space.this.makeRoom(tally, more);
                    }
                }
                // Bytes already written count twice here, so this refuses early rather than late.
                if (Space.this.files.usableSpace(Space.this.blobs) - Space.this.total.arriving
                        - more < Space.this.reserve) {
                    throw new StoreFullException("Taking " + more + " more bytes would leave less than "
                            + Space.this.reserve + " bytes of disk free");
                }
                this.tallies.forEach(tally -> tally.arriving += more);
                this.taken = size;
            }
        }

        /** Both before anything is removed, and as differences, since a sum could wrap. */
        private void refuseWhatNoRemovalHelps(final long size, final long more) throws IOException {
            if (this.tallies.stream().anyMatch(tally -> size > tally.limit)) {
                throw new IOException("The content takes " + size + " bytes, more than a quota allows");
            }
            if (this.tallies.stream().anyMatch(tally -> more > tally.limit - tally.arriving)) {
                throw new StoreFullException("Running downloads leave no room for " + more + " more bytes");
            }
        }

        /** Counts what was taken as stored from now on. */
        void keep() {
            synchronized (Space.this.monitor) {
                this.tallies.forEach(tally -> tally.stored += this.taken);
                this.giveBack();
            }
        }

        /** Gives back what is still taken: nothing, once it was kept or given back. */
        void giveBack() {
            synchronized (Space.this.monitor) {
                this.tallies.forEach(tally -> tally.arriving -= this.taken);
                this.taken = 0;
            }
        }
    }
}
