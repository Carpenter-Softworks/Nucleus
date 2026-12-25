package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;

/** What the store's limits remove, and what they refuse. */
@Timeout(10)
class SpaceTest {

    private final InMemoryCacheIndex index = new InMemoryCacheIndex();

    @TempDir
    private Path root;

    private static Resource resource(final String repository, final String path) {
        return new Resource(new ResourceKey(repository, "https://upstream.example", path), false,
                Verification.UNVERIFIED);
    }

    private static Resource resource(final String path) {
        return resource("releases", path);
    }

    private static StoreLimits total(final long total) {
        return new StoreLimits(total, Map.of(), 0);
    }

    private BlobStore open(final long total) throws IOException {
        return BlobStore.open(this.root, this.index, total(total));
    }

    private static void write(final StagedBlob staged, final String text) throws IOException {
        final var content = text.getBytes(StandardCharsets.US_ASCII);
        staged.write(content, 0, content.length);
    }

    private static StoredBlob store(final BlobStore store, final Resource resource, final String text)
            throws IOException {
        try (var staged = store.stage(resource, Set.of())) {
            write(staged, text);
            return staged.publish(Optional.empty());
        }
    }

    private static void assertFull(final StagedBlob staged, final long length) {
        assertThrows(StoreFullException.class, () -> staged.expect(length));
    }

    private static void assertTooLarge(final BlobStore store, final Resource resource, final long length)
            throws IOException {
        try (var staged = store.stage(resource, Set.of())) {
            final var failure = assertThrows(IOException.class, () -> staged.expect(length));
            assertEquals(IOException.class, failure.getClass());
        }
    }

    /** Which of the resources are found, by path. */
    private static List<String> found(final BlobStore store, final Resource... resources) throws IOException {
        final var found = new ArrayList<String>();
        for (final var resource : resources) {
            if (store.find(resource).isPresent()) {
                found.add(resource.key().path());
            }
        }
        return found;
    }

    /** No entry without its file, and no file without its entry. */
    private void assertConsistent() throws IOException {
        try (var files = Files.walk(this.root.resolve("blobs"))) {
            assertEquals(
                    this.index.contents(Optional.empty()).keySet().stream().map(Digest::hex)
                            .collect(Collectors.toSet()),
                    files.filter(Files::isRegularFile).map(file -> file.getFileName().toString())
                            .collect(Collectors.toSet()));
        }
    }

    @Test
    void oldestContentGoesFirst() throws IOException {
        final var store = this.open(30);
        final var a = resource("a");
        final var b = resource("b");
        final var c = resource("c");
        final var d = resource("d");
        store(store, a, "aaaaaaaaaa");
        store(store, b, "bbbbbbbbbb");
        store(store, c, "cccccccccc");
        assertTrue(store.find(a).isPresent());
        store(store, d, "dddddddddd");
        assertEquals(List.of("a", "c", "d"), found(store, a, b, c, d));
        this.assertConsistent();
    }

    @Test
    void tenthIsFreedAtOnce() throws IOException {
        final var store = this.open(20);
        final var resources = IntStream.range(0, 21).mapToObj(i -> resource("r" + i)).toArray(Resource[]::new);
        for (var i = 0; i < resources.length; i++) {
            store(store, resources[i], String.valueOf((char) ('A' + i)));
        }
        assertEquals(19, found(store, resources).size());
        assertEquals(Optional.empty(), store.find(resources[1]));
        this.assertConsistent();
    }

    @Test
    void sharedContentCountsInEachRepositoryAndOnceOverall() throws IOException {
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(25, Map.of("a", 10L, "b", 10L), 0));
        final var inA = resource("a", "x");
        final var inB = resource("b", "x");
        final var more = resource("c", "more");
        store(store, inA, "xxxxxxxxxx");
        store(store, inB, "xxxxxxxxxx");
        // Both publications of x are counted until the next look into the index, which this forces.
        store(store, more, "yyyyyyyyyy");
        assertEquals(List.of("x", "x", "more"), found(store, inA, inB, more), "shared content takes its size once");
        this.assertConsistent();
    }

    @Test
    void fileAnotherRepositoryUsesStays() throws IOException {
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(100, Map.of("a", 10L, "b", 10L), 0));
        final var inA = resource("a", "x");
        final var inB = resource("b", "x");
        final var next = resource("a", "next");
        store(store, inA, "xxxxxxxxxx");
        final var shared = store(store, inB, "xxxxxxxxxx");
        store(store, next, "y");
        assertEquals(List.of("x", "next"), found(store, inA, inB, next), "the content counts in full in a");
        assertEquals(Optional.empty(), store.find(inA));
        assertTrue(Files.exists(shared.file()));
        this.assertConsistent();
    }

    @Test
    void replacedContentGoesBeforeAnythingIsEvicted() throws IOException {
        final var store = this.open(30);
        final var kept = resource("kept");
        final var changing = resource("changing");
        final var added = resource("added");
        store(store, kept, "kkkkkkkk");
        final var replaced = store(store, changing, "11111111");
        store(store, changing, "22222222");
        store(store, added, "aaaaaaaa");
        assertEquals(List.of("kept", "changing", "added"), found(store, kept, changing, added));
        assertFalse(Files.exists(replaced.file()));
        this.assertConsistent();
    }

    @Test
    void failedContentGivesItsRoomBack() throws IOException {
        final var store = this.open(10);
        final var jar = resource("jar");
        try (var staged = store.stage(jar, Set.of())) {
            staged.expect(10);
        }
        final var closed = store.stage(jar, Set.of());
        write(closed, "12345678");
        closed.close();
        closed.close();
        final var other = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
        try (var refused = store.stage(jar, Set.of(other))) {
            write(refused, "12345678");
            assertThrows(UntrustedContentException.class, () -> refused.publish(Optional.empty()));
        }
        try (var interrupted = store.stage(jar, Set.of())) {
            write(interrupted, "1234567");
            Thread.currentThread().interrupt();
            assertThrows(ClosedByInterruptException.class, () -> write(interrupted, "8"));
            assertTrue(Thread.interrupted());
        }
        store(store, jar, "abcdefghij");
        this.assertConsistent();
    }

    /** A store of ten bytes in which the first commit, one for the resource, takes effect and fails all the same. */
    private BlobStore failingAfterCommit(final Resource resource, final long size) throws IOException {
        final var pending = new AtomicBoolean(true);
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith("commit") && pending.getAndSet(false)) {
                final var sha256 = new Digest(DigestAlgorithm.SHA256, step.substring(step.lastIndexOf(':') + 1));
                this.index.publish(resource.key(),
                        new CacheEntry(sha256, size, Verification.UNVERIFIED, Optional.empty()));
                throw new IOException("commit");
            }
        });
        return BlobStore.open(this.root, steps, total(10), steps);
    }

    @Test
    void failedPublicationCountsAsStored() throws IOException {
        final var jar = resource("jar");
        final var store = this.failingAfterCommit(jar, 8);
        assertThrows(IOException.class, () -> store(store, jar, "12345678"));
        store(store, resource("next"), "abcdefgh");
        assertEquals(Optional.empty(), store.find(jar));
        this.assertConsistent();
    }

    /** The replaced content alone makes enough room. */
    @Test
    void contentWhoseCommitTookEffectStays() throws IOException {
        final var jar = resource("jar");
        final var store = this.failingAfterCommit(jar, 4);
        assertThrows(IOException.class, () -> store(store, jar, "1234"));
        store(store, resource("changing"), "xx");
        store(store, resource("changing"), "yy");
        store(store, resource("next"), "abc");
        assertEquals(List.of("jar"), found(store, jar));
        this.assertConsistent();
    }

    /** A store of ten bytes in which the first step that starts like this fails, without effect. */
    private BlobStore failingOnce(final String failing) throws IOException {
        final var pending = new AtomicBoolean(true);
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith(failing) && pending.getAndSet(false)) {
                throw new IOException(failing);
            }
        });
        return BlobStore.open(this.root, steps, total(10), steps);
    }

    /** Both files lost their entries before the first deletion failed, and still take their room. */
    @Test
    void filesLeftByFailedDeletionGoNextTime() throws IOException {
        final var store = this.failingOnce("delete");
        store(store, resource("a"), "aaaaa");
        store(store, resource("b"), "bbbbb");
        assertThrows(IOException.class, () -> store(store, resource("large"), "llllllllll"));
        store(store, resource("small"), "s");
        this.assertConsistent();
    }

    @Test
    void fileLeftByFailedPublicationGoesNextTime() throws IOException {
        final var store = this.failingOnce("commit");
        assertThrows(IOException.class, () -> store(store, resource("jar"), "12345678"));
        store(store, resource("next"), "abcdefgh");
        this.assertConsistent();
    }

    @ParameterizedTest
    @ValueSource(longs = { 11, Long.MAX_VALUE })
    void contentLargerThanItsLimitEvictsNothing(final long length) throws IOException {
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(10, Map.of("small", 5L), 0));
        final var kept = resource("kept");
        store(store, kept, "kkkkk");
        assertTooLarge(store, resource("new"), length);
        assertTooLarge(store, resource("small", "new"), 6);
        assertEquals(List.of("kept"), found(store, kept));
        this.assertConsistent();
    }

    @ParameterizedTest
    @ValueSource(strings = { "releases", "small" })
    void noRoomBesideRunningDownloadsEvictsNothing(final String repository) throws IOException {
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(20, Map.of("small", 10L), 0));
        final var kept = resource(repository, "kept");
        store(store, kept, "k");
        try (var running = store.stage(resource(repository, "running"), Set.of());
                var next = store.stage(resource(repository, "next"), Set.of())) {
            final long limit = "small".equals(repository) ? 10 : 20;
            running.expect(limit - 4);
            assertFull(next, 5);
        }
        assertEquals(List.of("kept"), found(store, kept));
        this.assertConsistent();
    }

    @Test
    void contentWithoutLengthNeverPassesTheLimit() throws IOException {
        final var store = this.open(10);
        final var kept = resource("kept");
        store(store, kept, "kkkk");
        try (var staged = store.stage(resource("growing"), Set.of())) {
            staged.expect(0);
            write(staged, "123");
            write(staged, "456");
            write(staged, "789");
            assertEquals(Optional.empty(), store.find(kept));
            final var failure = assertThrows(IOException.class, () -> write(staged, "abc"));
            assertEquals(IOException.class, failure.getClass());
            assertEquals(9, staged.size());
            assertThrows(IllegalStateException.class, () -> staged.publish(Optional.empty()));
        }
        this.assertConsistent();
        store(store, kept, "kkkkkkkkkk");
    }

    @Test
    void reserveIsKeptFreeAndHitsAreFound() throws IOException {
        final var stored = store(this.open(10), resource("kept"), "kkkk");
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(10, Map.of(), Long.MAX_VALUE));
        assertEquals(Optional.of(stored), store.find(resource("kept")));
        try (var staged = store.stage(resource("new"), Set.of())) {
            assertInstanceOf(StoreFullException.class, assertThrows(IOException.class, () -> write(staged, "n")));
            assertThrows(IllegalStateException.class, () -> staged.expect(1));
        }
        this.assertConsistent();
    }

    /** What running downloads took counts against the free disk, up to the last byte of it. */
    @Test
    void roomThatRunningDownloadsTookIsNotFree() throws IOException {
        final var disk = new FileOps() {
            @Override
            long usableSpace(final Path directory) {
                return 100;
            }
        };
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(1000, Map.of(), 90), disk);
        try (var running = store.stage(resource("running"), Set.of());
                var next = store.stage(resource("next"), Set.of())) {
            running.expect(10);
            running.expect(10);
            assertFull(next, 1);
        }
    }

    @Test
    void reopenedStoreCountsWhatItHolds() throws IOException {
        final var limits = new StoreLimits(100, Map.of("releases", 10L), 0);
        final var old = resource("old");
        store(BlobStore.open(this.root, this.index, limits), old, "oooooooo");
        final var store = BlobStore.open(this.root, this.index, limits);
        store(store, resource("new"), "nnnnnnnn");
        assertEquals(Optional.empty(), store.find(old));
        this.assertConsistent();
    }

    /**
     * The content is unreferenced, and is published again while another download makes room: its new entry is not there
     * yet, so only the lock keeps its file.
     */
    @Test
    void contentPublishedAgainDuringCollectionStays() throws Exception {
        final var changing = resource("changing");
        final var again = resource("again");
        final var holding = new AtomicBoolean();
        final var opened = new CompletableFuture<BlobStore>();
        final var eviction = new FutureTask<Void>(() -> {
            try (var staged = opened.join().stage(resource("other"), Set.of())) {
                staged.expect(4);
            }
            return null;
        });
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith("commit") && holding.get()) {
                final var evictor = Thread.ofVirtual().start(eviction);
                while (EnumSet.of(Thread.State.NEW, Thread.State.RUNNABLE).contains(evictor.getState())) {
                    Thread.onSpinWait();
                }
            }
        });
        final var store = BlobStore.open(this.root, steps, total(12), steps);
        opened.complete(store);
        store(store, changing, "xxxx");
        store(store, changing, "yyyy");
        holding.set(true);
        final var stored = store(store, again, "xxxx");
        eviction.get();
        assertEquals("xxxx", Files.readString(stored.file()));
        assertEquals(Optional.of(stored), store.find(again));
        this.assertConsistent();
    }

    @Test
    void contentThatHoldsItsRoomDoesNotWaitForRemoval() throws IOException {
        final var running = new CompletableFuture<StagedBlob>();
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith("drop")) {
                CompletableFuture.runAsync(() -> {
                    try {
                        write(running.join(), "rr");
                    } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }).orTimeout(5, TimeUnit.SECONDS).join();
            }
        });
        final var store = BlobStore.open(this.root, steps, total(8), steps);
        store(store, resource("old"), "oooo");
        try (var staged = store.stage(resource("running"), Set.of())) {
            staged.expect(2);
            running.complete(staged);
            store(store, resource("new"), "nnnn");
            assertEquals(2, staged.size());
        }
        this.assertConsistent();
    }

    @Test
    void openFileOutlivesItsEviction() throws IOException {
        final var store = this.open(4);
        final var stored = store(store, resource("old"), "oooo");
        try (var reader = FileChannel.open(stored.file(), StandardOpenOption.READ)) {
            store(store, resource("new"), "nnnn");
            assertFalse(Files.exists(stored.file()));
            final var content = ByteBuffer.allocate(8);
            assertEquals(4, reader.read(content));
            assertEquals("oooo", new String(content.array(), 0, 4, StandardCharsets.US_ASCII));
        }
        this.assertConsistent();
    }
}
