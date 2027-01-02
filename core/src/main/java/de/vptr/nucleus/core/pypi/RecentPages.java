package de.vptr.nucleus.core.pypi;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.SharedFetch;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;

/** The pages of the projects whose requests began in the last minute. Safe for concurrent use. */
final class RecentPages {

    /**
     * The most that {@link #maxPage} can be, whatever is configured. One of 2,904 measured pages is larger (ADR-34).
     */
    static final int MAX_PAGE = 16 << 20;
    /** The least that an entry counts towards {@link #maxKept}, which bounds how many there are. */
    private static final int LEAST = 64 << 10;
    private static final int BLOCK = 64 << 10;
    private static final long TIME = Duration.ofMinutes(1).toNanos();

    /** The most that all entries count together, which bounds the memory that pages take between requests. */
    private final long maxKept;
    /**
     * The most bytes of a page that is kept, which bounds what one reading holds. A larger one is parsed while it
     * arrives. One above the total would push out every other page and then itself.
     */
    private final long maxPage;
    private final LongSupplier nanoClock;
    /** By project, in the order they were put, which is not that of their age. */
    private final SequencedMap<String, Entry> entries = new LinkedHashMap<>();
    /** The readings that run. It holds none that is done. */
    private final Map<Key, Reading> readings = new HashMap<>();

    RecentPages(final long maxKept, final LongSupplier nanoClock) {
        this.maxKept = maxKept;
        this.maxPage = Math.min(MAX_PAGE, maxKept);
        this.nanoClock = nanoClock;
    }

    /** A page as the mirror sent it. Not a record: its text would hold the URL, which can have a signed query. */
    static final class Page {

        private final List<byte[]> blocks;
        private final int length;
        private final URI url;
        private final boolean fromOrigin;

        private Page(final List<byte[]> blocks, final int length, final URI url, final boolean fromOrigin) {
            this.blocks = blocks;
            this.length = length;
            this.url = url;
            this.fromOrigin = fromOrigin;
        }

        InputStream open() {
            return new SequenceInputStream(
                    Collections.enumeration(this.blocks.stream().map(ByteArrayInputStream::new).toList()));
        }

        URI url() {
            return this.url;
        }

        boolean fromOrigin() {
            return this.fromOrigin;
        }
    }

    /** A mirror is the very instance: another one may have another login. */
    private record Key(Mirrors.Mirror mirror, String project) {
    }

    /** A page, or nothing for one that is too large, its mirror, and when its request began. */
    private record Entry(Mirrors.Mirror mirror, long began, Optional<Page> page) {

        long size() {
            return Math.max(LEAST, this.page.map(read -> read.length).orElse(0));
        }
    }

    /** The time by which pages age. The caller of {@link #keeping} takes it before its request. */
    long now() {
        return this.nanoClock.getAsLong();
    }

    /**
     * The mirror's page: a kept one, the one that is being read, or a new one. Empty if it is too large to keep; then
     * the caller asks for it itself and reads it as a stream. It closes the answer of the request itself.
     */
    Optional<Page> get(final Mirrors.Mirror mirror, final String project,
            final SharedFetch.Source<UpstreamAnswer> request) throws IOException {
        final var key = new Key(mirror, project);
        final Reading reading;
        synchronized (this) {
            this.forget();
            final var present = Optional.ofNullable(this.entries.get(project));
            final var kept = present.filter(entry -> entry.mirror().equals(mirror));
            if (kept.isPresent()) {
                return kept.get().page();
            }
            var found = this.readings.get(key);
            if (found == null || !found.serves(present)) {
                found = new Reading(key, request);
                this.readings.put(key, found);
            }
            reading = found;
        }
        return reading.fetch.get("Interrupted while waiting for a page");
    }

    /**
     * The answer's body. Once it was read to its end, the page is kept, unless the project's present one is of a later
     * request.
     *
     * @param began
     *            {@link #now} before the request was made
     */
    InputStream keeping(final Mirrors.Mirror mirror, final String project, final long began,
            final UpstreamAnswer answer) {
        final var key = new Key(mirror, project);
        return this.noteIfTooLarge(key, began, answer) ? answer.body() : new CopiedBody(key, began, answer);
    }

    /** Whether the page is too large by its declared length, which is then remembered. */
    private boolean noteIfTooLarge(final Key key, final long began, final UpstreamAnswer answer) {
        final var large = answer.length().orElse(0) > this.maxPage;
        if (large) {
            this.offer(key, began, Optional.empty());
        }
        return large;
    }

    private Optional<Page> read(final Key key, final long began, final SharedFetch.Source<UpstreamAnswer> request)
            throws IOException {
        try (var answer = request.fetch()) {
            return this.noteIfTooLarge(key, began, answer) ? Optional.empty() : this.readWhole(key, began, answer);
        }
    }

    private Optional<Page> readWhole(final Key key, final long began, final UpstreamAnswer answer) throws IOException {
        try (var body = new CopiedBody(key, began, answer)) {
            return body.whole();
        }
    }

    /** Puts the entry in place of the project's, of any mirror, unless that one's request began later. */
    private synchronized void offer(final Key key, final long began, final Optional<Page> page) {
        final var present = this.entries.get(key.project());
        if (present == null || began - present.began() >= 0) {
            this.entries.putLast(key.project(), new Entry(key.mirror(), began, page));
            this.forget();
        }
    }

    /** Not a reading that has taken its place. */
    private synchronized void drop(final Key key, final Reading reading) {
        this.readings.remove(key, reading);
    }

    /**
     * Removes the entries that are too old, and then the first ones as long as all count too much. The caller holds the
     * lock.
     */
    private void forget() {
        final var now = this.now();
        this.entries.values().removeIf(entry -> now - entry.began() >= TIME);
        var total = this.entries.values().stream().mapToLong(Entry::size).sum();
        while (total > this.maxKept) {
            total -= this.entries.pollFirstEntry().getValue().size();
        }
    }

    /** One request for a page and the reading of its answer, for all who need it. */
    private final class Reading {

        private final long since = RecentPages.this.now();
        private final SharedFetch<Optional<Page>> fetch;

        private Reading(final Key key, final SharedFetch.Source<UpstreamAnswer> request) {
            this.fetch = new SharedFetch<>(() -> {
                final var page = RecentPages.this.read(key, this.since, request);
                RecentPages.this.drop(key, this);
                return page;
            }, () -> RecentPages.this.drop(key, this));
        }

        /** Not if it is a minute old, nor if the project has a page of a later request. The caller holds the lock. */
        private boolean serves(final Optional<Entry> present) {
            return RecentPages.this.now() - this.since < TIME
                    && present.map(entry -> entry.began() - this.since <= 0).orElse(true);
        }
    }

    /**
     * The body of an answer, which copies what is read of it into blocks, until the page is whole or given up. So
     * nothing is allocated from a declared length, and no array is of a page's size.
     */
    private final class CopiedBody extends InputStream {

        private final Key key;
        private final long began;
        private final InputStream body;
        private final URI url;
        private final boolean fromOrigin;
        /** The full blocks. Empty once nothing is to be copied any more. */
        private Optional<List<byte[]>> copied = Optional.of(new ArrayList<>());
        /** The block that is being filled. */
        private ByteBuffer block = ByteBuffer.allocate(BLOCK);
        /** The page once it is whole. */
        private Optional<Page> page = Optional.empty();

        private CopiedBody(final Key key, final long began, final UpstreamAnswer answer) {
            this.key = key;
            this.began = began;
            this.body = answer.body();
            this.url = answer.url();
            this.fromOrigin = answer.fromOrigin();
        }

        /** Reads the body to its end, or until the page turns out to be too large. */
        private Optional<Page> whole() throws IOException {
            final var buffer = new byte[8 << 10];
            var read = 0;
            while (read >= 0 && this.copied.isPresent()) {
                read = this.read(buffer);
            }
            return this.page;
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int count) throws IOException {
            final var wanted = this.copied;
            // A failure leaves nothing to keep.
            this.copied = Optional.empty();
            final var read = this.body.read(buffer, offset, count);
            if (wanted.isPresent()) {
                final var blocks = wanted.get();
                final var length = blocks.size() * BLOCK + this.block.position();
                if (read < 0) {
                    blocks.add(Arrays.copyOf(this.block.array(), this.block.position()));
                    this.page = Optional.of(new Page(List.copyOf(blocks), length, this.url, this.fromOrigin));
                    RecentPages.this.offer(this.key, this.began, this.page);
                } else if (length + read > RecentPages.this.maxPage) {
                    RecentPages.this.offer(this.key, this.began, Optional.empty());
                } else {
                    this.copy(blocks, buffer, offset, read);
                    this.copied = wanted;
                }
            }
            return read;
        }

        @Override
        public int read() throws IOException {
            final var one = new byte[1];
            return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        private void copy(final List<byte[]> blocks, final byte[] bytes, final int offset, final int count) {
            var done = 0;
            while (done < count) {
                final var fits = Math.min(count - done, this.block.remaining());
                this.block.put(bytes, offset + done, fits);
                done += fits;
                if (!this.block.hasRemaining()) {
                    blocks.add(this.block.array());
                    this.block = ByteBuffer.allocate(BLOCK);
                }
            }
        }

        /** Closes the answer's body, without reading the rest. */
        @Override
        public void close() throws IOException {
            this.copied = Optional.empty();
            this.body.close();
        }
    }
}
