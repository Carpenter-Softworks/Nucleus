package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;

/** What the store's limits remove, and what they refuse. */
@Timeout(value = 10, threadMode = ThreadMode.SEPARATE_THREAD)
@SuppressWarnings("PMD.TooManyMethods") // one test for each rule of the limits and each way removal can fail
class SpaceTest {

    private final InMemoryCacheIndex index = new InMemoryCacheIndex();

    @TempDir
    private Path root;

    private static Resource resource(final String repository, final String path) {
        return new Resource(new ResourceKey(repository, "https://upstream.example", path), BlobStoreTest.CHANGING,
                Verification.UNVERIFIED);
    }

    private static Resource resource(final String path) {
        return resource("releases", path);
    }

    private static StoreLimits total(final long total) {
        return new StoreLimits(total, Map.of(), 0);
    }

    private BlobStore open(final long total) throws IOException {
        return BlobStore.open(this.root, this.index, total(total), BlobStoreTest.NO_RULES);
    }

    private static void write(final StagedBlob staged, final String text) throws IOException {
        final var content = text.getBytes(StandardCharsets.US_ASCII);
        staged.write(content, 0, content.length);
    }

    private static StoredBlob store(final BlobStore store, final Resource resource, final String text)
            throws IOException {
        try (var staged = staging(store, resource)) {
            write(staged, text);
            return staged.publish(Optional.empty());
        }
    }

    private static void assertFull(final StagedBlob staged, final long length) {
        assertThrows(StoreFullException.class, () -> staged.expect(length));
    }

    private static void assertTooLarge(final BlobStore store, final Resource resource, final long length)
            throws IOException {
        try (var staged = staging(store, resource)) {
            final var failure = assertThrows(IOException.class, () -> staged.expect(length));
            assertEquals(RefusedContentException.class, failure.getClass());
        }
    }

    /** Stages content that embeds nothing and advertises no digest. */
    private static StagedBlob staging(final BlobStore store, final Resource resource) throws IOException {
        return store.stage(resource, Set.of(), Optional.empty());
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

    /** A disk of so many bytes, of which each file under the root takes its own. */
    private FileOps disk(final long capacity) {
        return new FileOps() {
            @Override
            long usableSpace(final Path directory) {
                try (var files = Files.walk(SpaceTest.this.root)) {
                    return capacity
                            - files.filter(Files::isRegularFile).mapToLong(file -> file.toFile().length()).sum();
                } catch (final IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
    }

    /** Parks between two looks, so that a virtual thread which waits here keeps no other off its CPU. */
    private static void awaitState(final Thread thread, final Thread.State state) {
        while (thread.getState() != state) {
            assertNotEquals(Thread.State.TERMINATED, thread.getState());
            LockSupport.parkNanos(1000);
        }
    }

    /** Waits until the thread waits for something, or is over. */
    static void awaitParked(final Thread thread) {
        while (EnumSet.of(Thread.State.NEW, Thread.State.RUNNABLE).contains(thread.getState())) {
            Thread.onSpinWait();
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
        assertEquals(List.of("a", "d"), found(store, a, b, c, d));
        this.assertConsistent();
    }

    @Test
    void tenthIsFreedAtOnce() throws IOException {
        final var store = this.open(20);
        final var resources = IntStream.range(0, 21).mapToObj(i -> resource("r" + i)).toArray(Resource[]::new);
        for (var i = 0; i < resources.length; i++) {
            store(store, resources[i], String.valueOf((char) ('A' + i)));
        }
        assertEquals(18, found(store, resources).size());
        assertEquals(Optional.empty(), store.find(resources[1]));
        this.assertConsistent();
    }

    @Test
    void sharedContentCountsInEachRepositoryAndOnceOverall() throws IOException {
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(25, Map.of("a", 10L, "b", 10L), 0),
                BlobStoreTest.NO_RULES);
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
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(100, Map.of("a", 10L, "b", 10L), 0),
                BlobStoreTest.NO_RULES);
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
    void forgottenContentGoesBeforeAnythingIsEvicted() throws IOException {
        final var store = this.open(20);
        final var kept = resource("kept");
        final var gone = resource("gone");
        final var added = resource("added");
        store(store, kept, "kkkkkkkk");
        final var forgotten = store(store, gone, "gggggggg");
        store.forget(gone.key());
        store(store, added, "aaaaaaaa");
        assertEquals(List.of("kept", "added"), found(store, kept, gone, added));
        assertFalse(Files.exists(forgotten.file()));
        this.assertConsistent();
    }

    /** Forgotten between a collection and the look that follows it, content would take room that nobody counts. */
    @Test
    void entryForgottenWhileRoomIsMadeStaysCounted() throws Exception {
        final var kept = resource("kept");
        final var changing = resource("changing");
        final var opened = new CompletableFuture<BlobStore>();
        final var forgetting = new FutureTask<Void>(() -> {
            opened.join().forget(kept.key());
            return null;
        });
        final var started = new AtomicBoolean();
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith("delete") && !started.getAndSet(true)) {
                awaitParked(Thread.ofVirtual().start(forgetting));
            }
        });
        final var store = BlobStore.open(this.root, steps, total(10), BlobStoreTest.NO_RULES, steps);
        opened.complete(store);
        store(store, changing, "11");
        store(store, changing, "22");
        store(store, kept, "kkkk");
        store(store, resource("first"), "ffff");
        forgetting.get();
        store(store, resource("second"), "ssss");
        try (var files = Files.walk(this.root.resolve("blobs"))) {
            assertTrue(files.filter(Files::isRegularFile).mapToLong(file -> file.toFile().length()).sum() <= 10);
        }
    }

    @Test
    void failedContentGivesItsRoomBack() throws IOException {
        final var store = this.open(10);
        final var jar = resource("jar");
        try (var staged = staging(store, jar)) {
            staged.expect(10);
        }
        final var closed = staging(store, jar);
        write(closed, "12345678");
        closed.close();
        closed.close();
        final var other = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
        try (var refused = store.stage(jar, Set.of(other), Optional.empty())) {
            write(refused, "12345678");
            assertThrows(UntrustedContentException.class, () -> refused.publish(Optional.empty()));
        }
        try (var interrupted = staging(store, jar)) {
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
                        new CacheEntry(sha256, size, Verification.UNVERIFIED, Optional.empty(), Instant.now()));
                throw new IOException("commit");
            }
        });
        return BlobStore.open(this.root, steps, total(10), BlobStoreTest.NO_RULES, steps);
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
        return BlobStore.open(this.root, steps, total(10), BlobStoreTest.NO_RULES, steps);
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
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(10, Map.of("small", 5L), 0),
                BlobStoreTest.NO_RULES);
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
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(20, Map.of("small", 10L), 0),
                BlobStoreTest.NO_RULES);
        final var kept = resource(repository, "kept");
        store(store, kept, "k");
        try (var running = staging(store, resource(repository, "running"));
                var next = staging(store, resource(repository, "next"))) {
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
        try (var staged = staging(store, resource("growing"))) {
            staged.expect(0);
            write(staged, "123");
            write(staged, "456");
            write(staged, "789");
            assertEquals(Optional.empty(), store.find(kept));
            final var failure = assertThrows(IOException.class, () -> write(staged, "abc"));
            assertEquals(RefusedContentException.class, failure.getClass());
            assertEquals(9, staged.size());
            assertThrows(IllegalStateException.class, () -> staged.publish(Optional.empty()));
        }
        this.assertConsistent();
        store(store, kept, "kkkkkkkkkk");
    }

    @Test
    void reserveIsKeptFreeAndHitsAreFound() throws IOException {
        final var stored = store(this.open(10), resource("kept"), "kkkk");
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(10, Map.of(), Long.MAX_VALUE),
                BlobStoreTest.NO_RULES);
        assertEquals(Optional.of(stored), store.find(resource("kept")));
        try (var staged = staging(store, resource("new"))) {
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
        final var store = BlobStore.open(this.root, this.index, new StoreLimits(1000, Map.of(), 90),
                BlobStoreTest.NO_RULES, disk);
        try (var running = staging(store, resource("running")); var next = staging(store, resource("next"))) {
            running.expect(10);
            running.expect(10);
            assertFull(next, 1);
        }
    }

    @Test
    void reopenedStoreCountsWhatItHolds() throws IOException {
        final var limits = new StoreLimits(100, Map.of("releases", 10L), 0);
        final var old = resource("old");
        store(BlobStore.open(this.root, this.index, limits, BlobStoreTest.NO_RULES), old, "oooooooo");
        final var store = BlobStore.open(this.root, this.index, limits, BlobStoreTest.NO_RULES);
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
            try (var staged = staging(opened.join(), resource("other"))) {
                write(staged, "eeee");
            }
            return null;
        });
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith("commit") && holding.get()) {
                awaitParked(Thread.ofVirtual().start(eviction));
            }
        });
        final var store = BlobStore.open(this.root, steps, total(12), BlobStoreTest.NO_RULES, steps);
        opened.complete(store);
        store(store, changing, "xxxx");
        store(store, changing, "yyyy");
        holding.set(true);
        final var stored = store(store, again, "xxxx");
        eviction.get();
        assertEquals("xxxx", Files.readString(stored.file()));
        assertEquals(Optional.of(stored), store.find(again));
        assertTrue(store.find(changing).isPresent(), "8 of 12 bytes are stored, so nothing had to go for 4 more");
        this.assertConsistent();
    }

    /**
     * A third download holds the monitor, so that the publication stops where it counts its content. Another download,
     * which has to remove something, must still be kept out then: it would find the entry and not count it.
     */
    @Test
    void removalStaysOutUntilPublishedContentIsCounted() throws Exception {
        final var changing = resource("changing");
        final var holding = new AtomicBoolean();
        final var release = new CountDownLatch(1);
        final var disk = new FileOps() {
            @Override
            long usableSpace(final Path directory) {
                if (holding.getAndSet(false)) {
                    try {
                        release.await();
                    } catch (final InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return Long.MAX_VALUE;
            }
        };
        final var opened = new CompletableFuture<BlobStore>();
        final var eviction = new FutureTask<Void>(() -> {
            try (var staged = staging(opened.join(), resource("other"))) {
                write(staged, "eeee");
            }
            return null;
        });
        final var evictor = Thread.ofVirtual().unstarted(eviction);
        final var third = new FutureTask<Void>(() -> {
            try (var staged = staging(opened.join(), resource("third"))) {
                staged.expect(1);
            }
            return null;
        });
        final var holder = Thread.ofVirtual().unstarted(third);
        final var arming = new AtomicBoolean();
        final var othersWait = new CountDownLatch(1);
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith("commit") && arming.get()) {
                evictor.start();
                awaitState(evictor, Thread.State.WAITING);
                holding.set(true);
                holder.start();
                awaitState(holder, Thread.State.WAITING);
                othersWait.countDown();
            }
        });
        final var store = BlobStore.open(this.root, steps, total(12), BlobStoreTest.NO_RULES, disk);
        opened.complete(store);
        store(store, changing, "xxxx");
        store(store, changing, "yyyy");
        arming.set(true);
        final var publication = new FutureTask<>(() -> {
            try {
                return store(store, resource("again"), "xxxx");
            } finally {
                // Also if it failed before the others wait, which shows below then.
                othersWait.countDown();
            }
        });
        final var publisher = Thread.ofVirtual().unstarted(publication);
        publisher.start();
        try {
            // Until the latch opens, a lock inside the JDK can block the publisher for a moment.
            othersWait.await();
            awaitState(publisher, Thread.State.BLOCKED);
            assertEquals(Thread.State.WAITING, evictor.getState());
        } finally {
            release.countDown();
        }
        publication.get();
        eviction.get();
        third.get();
        assertTrue(store.find(changing).isPresent());
        this.assertConsistent();
    }

    @Test
    void contentGoesAsBytesArrive() throws IOException {
        final var store = this.open(10);
        final var a = resource("a");
        final var b = resource("b");
        store(store, a, "aaaaa");
        store(store, b, "bbbbb");
        try (var staged = staging(store, resource("new"))) {
            staged.expect(6);
            assertEquals(List.of("a", "b"), found(store, a, b), "a declared length alone removes nothing");
            write(staged, "123");
            assertEquals(List.of("b"), found(store, b, a));
            write(staged, "456");
            assertEquals(List.of(), found(store, a, b));
            staged.publish(Optional.empty());
        }
        assertEquals(List.of("new"), found(store, resource("new")));
        this.assertConsistent();
    }

    @Test
    void declaredLengthAloneEvictsNothing() throws IOException {
        final var store = this.open(100);
        store(store, resource("a"), "aaaa");
        store(store, resource("other", "b"), "bbbb");
        try (var staged = staging(store, resource("large"))) {
            staged.expect(100);
        }
        assertEquals(List.of("a", "b"), found(store, resource("a"), resource("other", "b")));
    }

    @Test
    void refusalForLackOfDiskEvictsNothing() throws IOException {
        final var disk = new FileOps() {
            @Override
            long usableSpace(final Path directory) {
                return 5;
            }
        };
        final var store = BlobStore.open(this.root, this.index, total(100), BlobStoreTest.NO_RULES, disk);
        store(store, resource("a"), "aaaa");
        store(store, resource("b"), "bbbb");
        store(store, resource("c"), "cccc");
        try (var staged = staging(store, resource("large"))) {
            assertFull(staged, 100);
        }
        assertEquals(List.of("a", "b", "c"), found(store, resource("a"), resource("b"), resource("c")));
    }

    /** The disk has 10 bytes free and the download is 50 long: the content that goes for it makes the rest. */
    @Test
    void fullStoreOnNearlyFullDiskTakesContentThatOldContentMakesRoomFor() throws IOException {
        final var store = BlobStore.open(this.root, this.index, total(100), BlobStoreTest.NO_RULES, this.disk(110));
        for (var i = 0; i < 10; i++) {
            store(store, resource("r" + i), String.valueOf(i).repeat(10));
        }
        try (var staged = staging(store, resource("large"))) {
            staged.expect(50);
            for (var i = 0; i < 5; i++) {
                write(staged, "llllllllll");
            }
            staged.publish(Optional.empty());
        }
        assertEquals(List.of("large"), found(store, resource("large")));
        this.assertConsistent();
    }

    @Test
    void writtenBytesCountOnceAgainstTheDisk() throws IOException {
        final var store = BlobStore.open(this.root, this.index, total(1000), BlobStoreTest.NO_RULES, this.disk(100));
        try (var running = staging(store, resource("running"));
                var next = staging(store, resource("next"));
                var last = staging(store, resource("last"))) {
            running.expect(60);
            write(running, "r".repeat(60));
            next.expect(40);
            assertFull(last, 1);
        }
    }

    /**
     * Content published again counts twice until the next look into the index, so the store seems nearly full and the
     * download seems to replace what is there. In truth it would grow into what is to stay free.
     */
    @Test
    void downloadStopsBeforeItTakesWhatIsToStayFree() throws IOException {
        final var disk = this.disk(60);
        final var store =
                BlobStore.open(this.root, this.index, new StoreLimits(100, Map.of(), 10), BlobStoreTest.NO_RULES, disk);
        for (var i = 0; i < 9; i++) {
            store(store, resource("r" + i), "xxxxxxxxxx");
        }
        try (var staged = staging(store, resource("large"))) {
            staged.expect(45);
            for (var i = 0; i < 4; i++) {
                write(staged, "llllllllll");
            }
            assertThrows(StoreFullException.class, () -> write(staged, "lllll"));
            assertEquals(10, disk.usableSpace(this.root));
        }
        assertTrue(store.find(resource("r0")).isPresent());
    }

    /** 30 bytes of the disk are free and 50 are to stay so, which only removing what is over the limit reaches. */
    @Test
    void loweredLimitOnFullDiskLetsContentInAndFreesTheDisk() throws IOException {
        final var before = this.open(100);
        final var resources = IntStream.range(0, 10).mapToObj(i -> resource("r" + i)).toArray(Resource[]::new);
        for (var i = 0; i < resources.length; i++) {
            store(before, resources[i], String.valueOf(i).repeat(10));
        }
        final var disk = this.disk(130);
        final var store =
                BlobStore.open(this.root, this.index, new StoreLimits(20, Map.of(), 50), BlobStoreTest.NO_RULES, disk);
        store(store, resource("new"), "nnnnn");
        assertEquals(List.of("r9"), found(store, resources));
        assertEquals(115, disk.usableSpace(this.root));
        this.assertConsistent();
    }

    /** Each removal makes room for the chunk that needs it and a tenth of the limit beside, so for 11 chunks. */
    @Test
    void downloadInFullStoreRemovesContentOncePerTenthOfTheLimit() throws IOException {
        final var steps = new RecordingSteps(this.root, this.index, step -> {
        });
        final var store = BlobStore.open(this.root, steps, total(100), BlobStoreTest.NO_RULES, steps);
        for (var i = 0; i < 100; i++) {
            store(store, resource("r" + i), String.valueOf((char) i));
        }
        try (var staged = staging(store, resource("growing"))) {
            for (var i = 0; i < 50; i++) {
                write(staged, "g");
            }
        }
        assertEquals(5, steps.steps().stream().filter(step -> step.startsWith("drop")).count());
    }

    @Test
    void temporaryFileThatCannotBeDeletedKeepsItsRoom() throws IOException {
        final var store = this.open(10);
        final var staged = staging(store, resource("stuck"));
        write(staged, "123456");
        try (var files = Files.list(this.root.resolve("staging"))) {
            // A directory with something in it, which cannot be deleted as a file.
            final var file = files.findFirst().orElseThrow();
            Files.delete(file);
            Files.createFile(Files.createDirectory(file).resolve("inside"));
        }
        assertThrows(DirectoryNotEmptyException.class, staged::close);
        try (var next = staging(store, resource("next"))) {
            assertFull(next, 5);
        }
        store(store, resource("small"), "abcd");
    }

    /** The index does what it was asked and fails all the same: dropping the entries, or forgetting their content. */
    @ParameterizedTest
    @ValueSource(strings = { "drop", "collect" })
    void victimsOfRemovalThatFailedAfterTakingEffectGoNextTime(final String failing) throws IOException {
        final var oldest = new CompletableFuture<Digest>();
        final var dropping = new AtomicBoolean();
        final var pending = new AtomicBoolean(true);
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            dropping.compareAndSet(false, step.startsWith("drop"));
            if (dropping.get() && step.startsWith(failing) && pending.getAndSet(false)) {
                if ("drop".equals(failing)) {
                    this.index.drop(Optional.empty(), Set.of(oldest.join()));
                } else {
                    this.index.collect();
                }
                throw new IOException(failing);
            }
        });
        final var store = BlobStore.open(this.root, steps, total(10), BlobStoreTest.NO_RULES, steps);
        oldest.complete(store(store, resource("a"), "aaaaa").entry().sha256());
        store(store, resource("b"), "bbbbb");
        assertThrows(IOException.class, () -> store(store, resource("c"), "c"));
        store(store, resource("d"), "d");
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
