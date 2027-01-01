package de.vptr.nucleus.core.pypi;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.SharedFetch;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;

/** Pages that were read in the last minute. Safe for concurrent use. */
final class RecentPages {

    static final int MAX_PAGE = 16 << 20;
    static final long MAX_KEPT = 64L << 20;

    /** The least that an entry counts towards {@link #MAX_KEPT}, which bounds how many there are. */
    private static final int LEAST = 64 << 10;
    private static final long TIME = Duration.ofMinutes(1).toNanos();

    private final LongSupplier nanoClock;
    /** The oldest first. */
    private final SequencedMap<Key, Kept> kept = new LinkedHashMap<>();
    /** The pages that are being read. It holds no fetch that is done. */
    private final Map<Key, SharedFetch<Optional<Page>>> running = new HashMap<>();
    /** What the kept entries count together. */
    private long total;

    RecentPages(final LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /** A page as the mirror sent it. Not a record: its text would hold the URL, which can have a signed query. */
    static final class Page {

        private final byte[] bytes;
        private final URI url;
        private final boolean fromOrigin;

        private Page(final byte[] bytes, final URI url, final boolean fromOrigin) {
            this.bytes = bytes;
            this.url = url;
            this.fromOrigin = fromOrigin;
        }

        InputStream open() {
            return new ByteArrayInputStream(this.bytes);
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

    /** A page, or nothing for one that is too large, and when it was read. */
    private record Kept(Optional<Page> page, long since) {

        long size() {
            return Math.max(LEAST, this.page.map(read -> read.bytes.length).orElse(0));
        }
    }

    /**
     * The page: a kept one, the one that is being read, or a new one. Empty if it is too large to keep; then the caller
     * asks for it itself and reads it as a stream. It closes the answer.
     */
    Optional<Page> get(final Mirrors.Mirror mirror, final String project,
            final SharedFetch.Source<UpstreamAnswer> request) throws IOException {
        final var key = new Key(mirror, project);
        final SharedFetch<Optional<Page>> fetch;
        synchronized (this) {
            this.forget();
            final var found = this.kept.get(key);
            if (found != null) {
                return found.page();
            }
            fetch = this.running.computeIfAbsent(key,
                    _ -> new SharedFetch<>(() -> this.read(key, request), failed -> this.drop(key, failed)));
        }
        return fetch.get("Interrupted while waiting for a page");
    }

    /** The answer's body. Once it was read to its end, the page is kept, in place of an older one. */
    InputStream keeping(final Mirrors.Mirror mirror, final String project, final UpstreamAnswer answer) {
        final var key = new Key(mirror, project);
        final var declared = answer.length().orElse(0);
        if (declared > MAX_PAGE) {
            this.keep(key, Optional.empty());
            return answer.body();
        }
        return new Keeping(key, answer, (int) declared);
    }

    private Optional<Page> read(final Key key, final SharedFetch.Source<UpstreamAnswer> request) throws IOException {
        var page = Optional.<Page>empty();
        try (var answer = request.fetch()) {
            if (answer.length().orElse(0) <= MAX_PAGE) {
                final var bytes = answer.body().readNBytes(MAX_PAGE + 1);
                if (bytes.length <= MAX_PAGE) {
                    page = Optional.of(new Page(bytes, answer.url(), answer.fromOrigin()));
                }
            }
        }
        this.finish(key, page);
        return page;
    }

    /** At once, so that whoever asks finds either the fetch or what it read. */
    private synchronized void finish(final Key key, final Optional<Page> page) {
        this.keep(key, page);
        this.running.remove(key);
    }

    private synchronized void drop(final Key key, final SharedFetch<Optional<Page>> failed) {
        this.running.remove(key, failed);
    }

    private synchronized void keep(final Key key, final Optional<Page> page) {
        // Removed first, so that it counts as the newest again.
        final var old = this.kept.remove(key);
        if (old != null) {
            this.total -= old.size();
        }
        final var entry = new Kept(page, this.nanoClock.getAsLong());
        this.kept.put(key, entry);
        this.total += entry.size();
        this.forget();
    }

    /** Removes the entries that are too old, and the oldest as long as there are too many. */
    private void forget() {
        final var now = this.nanoClock.getAsLong();
        while (!this.kept.isEmpty()
                && (this.total > MAX_KEPT || now - this.kept.firstEntry().getValue().since() >= TIME)) {
            this.total -= this.kept.pollFirstEntry().getValue().size();
        }
    }

    /** The body of an answer, with a copy of what was read of it until the page is kept or given up. */
    private final class Keeping extends InputStream {

        private final Key key;
        private final InputStream body;
        private final URI url;
        private final boolean fromOrigin;
        /** Empty once nothing is to be kept any more. */
        private Optional<ByteArrayOutputStream> held;

        private Keeping(final Key key, final UpstreamAnswer answer, final int declared) {
            this.key = key;
            this.body = answer.body();
            this.url = answer.url();
            this.fromOrigin = answer.fromOrigin();
            // Of the declared length, so that it does not grow beyond the page.
            this.held = Optional.of(new ByteArrayOutputStream(declared));
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            final var holding = this.held;
            // A failure leaves nothing to keep.
            this.held = Optional.empty();
            final var read = this.body.read(buffer, offset, length);
            if (holding.isPresent()) {
                final var copy = holding.get();
                if (read < 0) {
                    RecentPages.this.keep(this.key,
                            Optional.of(new Page(copy.toByteArray(), this.url, this.fromOrigin)));
                } else if (copy.size() + read > MAX_PAGE) {
                    RecentPages.this.keep(this.key, Optional.empty());
                } else {
                    copy.write(buffer, offset, read);
                    this.held = holding;
                }
            }
            return read;
        }

        @Override
        public int read() throws IOException {
            final var one = new byte[1];
            return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        /** Closes the answer's body, without reading the rest. */
        @Override
        public void close() throws IOException {
            this.held = Optional.empty();
            this.body.close();
        }
    }
}
