package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;

/** What opening the store removes, what it leaves, and when it refuses. */
@Timeout(10)
class RecoveryTest {

    private static final String UNMOUNTED =
            "The cache index lists content, but none of it is intact in the store directory. "
                    + "Is its volume mounted? See \"Starting with an empty store\" in docs/operations.md";
    private static final String BLANK = "The store directory holds content, but no store was ever opened with this "
            + "database, so the first-use history may be lost. "
            + "See \"Starting with an empty database\" in docs/operations.md";

    private final InMemoryCacheIndex index = new InMemoryCacheIndex();

    @TempDir
    private Path root;

    /** Immutable, so that each leaves a first use. */
    private static Resource resource(final String path) {
        return new Resource(new ResourceKey("releases", "https://upstream.example", path), Optional.empty(),
                Verification.UNVERIFIED);
    }

    private static Digest digest(final String text) {
        try {
            return Digest.ofBytes(DigestAlgorithm.SHA256,
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private BlobStore open() throws IOException {
        return BlobStore.open(this.root, this.index, BlobStoreTest.ROOMY);
    }

    private static StoredBlob store(final BlobStore store, final Resource resource, final String text)
            throws IOException {
        // Not closed: after a step that throws, this leaves what a crash does.
        final var staged = store.stage(resource, Set.of());
        final var content = text.getBytes(StandardCharsets.US_ASCII);
        staged.write(content, 0, content.length);
        final var stored = staged.publish(Optional.empty());
        staged.close();
        return stored;
    }

    /** The file that content with this text has in the store, there or not. */
    private Path blob(final String text) {
        final var sha256 = digest(text);
        return BlobStore.shard(this.root.resolve("blobs"), sha256).resolve(sha256.hex());
    }

    private Path staged() {
        return this.root.resolve("staging").resolve(UUID.randomUUID().toString());
    }

    /** Every file, link and directory under the root, with the size of each file. */
    private Map<Path, Long> listing() throws IOException {
        try (var paths = Files.walk(this.root)) {
            final var listing = new TreeMap<Path, Long>();
            for (final var path : paths.toList()) {
                listing.put(path, Files.isRegularFile(path) ? Files.size(path) : -1L);
            }
            return listing;
        }
    }

    /** No entry without its file, no file without its entry, and nothing in {@code staging}. */
    private void assertConsistent() throws IOException {
        final var listed = this.index.contents(Optional.empty());
        try (var files = Files.walk(this.root.resolve("blobs"));
                var staged = Files.list(this.root.resolve("staging"))) {
            assertEquals(
                    listed.entrySet().stream()
                            .collect(Collectors.toMap(content -> content.getKey().hex(), Map.Entry::getValue)),
                    files.filter(Files::isRegularFile).collect(
                            Collectors.toMap(file -> file.getFileName().toString(), file -> file.toFile().length())));
            assertEquals(0, staged.count());
        }
    }

    private void assertFirstUse(final Resource resource, final String text) {
        assertEquals(digest(text), this.index.claimFirstUse(resource.key(), digest("another")), "history");
    }

    /** Fails at the first step that starts so, without effect. */
    private RecordingSteps failingAt(final String failing, final IOException cause) {
        return new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith(failing)) {
                throw cause;
            }
        });
    }

    @ParameterizedTest
    @CsvSource({ "claim, 1, 0, false", "sync file, 1, 0, true", "rename, 1, 0, true",
            "sync directory /blobs/, 0, 1, true", "commit, 0, 1, true" })
    void startRemovesWhatCrashesLeave(final String failing, final int temporary, final int unreferenced,
            final boolean claimed) throws IOException {
        final var kept = resource("kept");
        final var lost = resource("lost");
        final var stored = store(this.open(), kept, "kkkk");
        final var cause = new IOException(failing);
        final var steps = this.failingAt(failing, cause);
        // Opening collects and syncs the layout, none of which fails here.
        final var crashing = BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, steps);
        assertSame(cause, assertThrows(IOException.class, () -> store(crashing, lost, "llll")));
        final var store = this.open();
        assertEquals(new Recovered(temporary, unreferenced, 0), store.recovered());
        this.assertConsistent();
        assertEquals(Optional.of(stored), store.find(kept));
        assertEquals(Optional.empty(), store.find(lost));
        this.assertFirstUse(kept, "kkkk");
        this.assertFirstUse(lost, claimed ? "llll" : "another");
    }

    @ParameterizedTest
    @CsvSource({ "drop, 0", "collect, 1", "delete, 1" })
    void crashWhileEvictingLeavesNoEntryWithoutFile(final String failing, final int unreferenced) throws IOException {
        final var old = resource("old");
        final var kept = resource("kept");
        final var limits = new StoreLimits(10, Map.of(), 0);
        final var before = BlobStore.open(this.root, this.index, limits);
        store(before, old, "oooo");
        store(before, kept, "kkkk");
        final var cause = new IOException(failing);
        final var evicting = new AtomicBoolean();
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            // Opening the store collects too, so only what comes with or after the eviction's drop counts.
            evicting.compareAndSet(false, step.startsWith("drop"));
            if (evicting.get() && step.startsWith(failing)) {
                throw cause;
            }
        });
        final var crashing = BlobStore.open(this.root, steps, limits, steps);
        assertSame(cause, assertThrows(IOException.class, () -> store(crashing, resource("new"), "nnnn")));
        final var store = this.open();
        this.assertConsistent();
        assertEquals(Optional.of(this.blob("kkkk")), store.find(kept).map(StoredBlob::file));
        assertEquals("drop".equals(failing), store.find(old).isPresent());
        assertEquals(new Recovered(1, unreferenced, 0), store.recovered());
        this.assertFirstUse(old, "oooo");
    }

    /** The store holds one of everything that a start removes. */
    @ParameterizedTest
    @ValueSource(strings = { "drop", "delete blobs/", "delete staging/", "collect", "record opening" })
    void crashDuringRecoveryIsSortedOutByTheNextStart(final String failing) throws IOException {
        final var before = this.open();
        final var kept = resource("kept");
        final var damaged = resource("damaged");
        final var replaced = new Resource(resource("replaced").key(), BlobStoreTest.CHANGING, Verification.UNVERIFIED);
        store(before, kept, "kkkk");
        final var cut = store(before, damaged, "dddd").file();
        Files.writeString(cut, "d");
        store(before, replaced, "1111");
        store(before, replaced, "2222");
        Files.createFile(this.staged());
        final var cause = new IOException(failing);
        final var steps = this.failingAt(failing, cause);
        assertSame(cause,
                assertThrows(IOException.class, () -> BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, steps)));
        final var store = this.open();
        this.assertConsistent();
        assertEquals(List.of(true, false, true), List.of(store.find(kept).isPresent(), store.find(damaged).isPresent(),
                store.find(replaced).isPresent()));
        this.assertFirstUse(damaged, "dddd");
        assertEquals(new Recovered(0, 0, 0), this.open().recovered());
    }

    /** Content without a first use can leave nothing in the index, which is still not a blank one. */
    @ParameterizedTest
    @ValueSource(strings = { "delete blobs/", "collect", "record opening" })
    void crashDuringRecoveryDoesNotMakeTheIndexLookLost(final String failing) throws IOException {
        final var mutable = new Resource(resource("only").key(), BlobStoreTest.CHANGING, Verification.UNVERIFIED);
        store(this.open(), mutable, "1111");
        this.index.evict(mutable.key());
        final var steps = this.failingAt(failing, new IOException(failing));
        assertThrows(IOException.class, () -> BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, steps));
        this.open();
        this.assertConsistent();
    }

    /** A download of mutable content records no first use, so the index holds nothing when its publication fails. */
    @Test
    void crashInTheFirstPublicationDoesNotRefuseTheNextStart() throws IOException {
        final var mutable = new Resource(resource("first").key(), BlobStoreTest.CHANGING, Verification.UNVERIFIED);
        final var cause = new IOException("commit");
        final var steps = this.failingAt("commit", cause);
        final var crashing = BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, steps);
        assertSame(cause, assertThrows(IOException.class, () -> store(crashing, mutable, "1111")));
        assertTrue(Files.exists(this.blob("1111")));
        assertEquals(Map.of(), this.index.contents(Optional.empty()));
        assertEquals(new Recovered(0, 1, 0), this.open().recovered());
        this.assertConsistent();
        // Asked only now, since asking records one: there was no first use to tell the index from a blank one.
        this.assertFirstUse(mutable, "another");
    }

    /** As after an eviction that stopped before it deleted the files. */
    @Test
    void collectionThatEmptiedTheIndexDoesNotRefuseTheNextStart() throws IOException {
        final var mutable = new Resource(resource("only").key(), BlobStoreTest.CHANGING, Verification.UNVERIFIED);
        store(this.open(), mutable, "1111");
        this.index.evict(mutable.key());
        this.index.collect();
        assertEquals(new Recovered(0, 1, 0), this.open().recovered());
        this.assertConsistent();
    }

    /** All that a first start can do: with blobs on disk or content listed it would be refused. */
    @ParameterizedTest
    @ValueSource(strings = { "delete staging/", "collect", "sync directory /", "record opening" })
    void failedFirstStartIsSortedOutByTheNextOne(final String failing) throws IOException {
        Files.createDirectories(this.root.resolve("staging"));
        Files.createFile(this.staged());
        final var cause = new IOException(failing);
        final var steps = this.failingAt(failing, cause);
        assertSame(cause,
                assertThrows(IOException.class, () -> BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, steps)));
        assertTrue(this.index.isBlank());
        this.open();
        assertFalse(this.index.isBlank());
        this.assertConsistent();
    }

    @Test
    void missingAndDamagedFilesLoseEntriesButNotHistory() throws IOException {
        final var before = this.open();
        final var resources = new ArrayList<Resource>();
        for (final var text : List.of("kept", "gone", "short", "long", "link", "directory")) {
            resources.add(resource(text));
            store(before, resources.getLast(), text);
        }
        Files.delete(this.blob("gone"));
        Files.writeString(this.blob("short"), "shor");
        Files.writeString(this.blob("long"), "longer");
        // Neither is a file of the store, whatever it leads to.
        final var target = Files.writeString(this.root.resolve("target"), "link");
        Files.delete(this.blob("link"));
        Files.createSymbolicLink(this.blob("link"), target);
        Files.delete(this.blob("directory"));
        Files.createDirectory(this.blob("directory"));
        final var store = this.open();
        assertEquals(new Recovered(0, 0, 5), store.recovered());
        assertEquals(Set.of(digest("kept")), this.index.contents(Optional.empty()).keySet());
        assertTrue(Files.exists(this.blob("kept")));
        assertTrue(Files.notExists(this.blob("short")));
        assertTrue(Files.notExists(this.blob("long")));
        assertTrue(Files.isSymbolicLink(this.blob("link")));
        assertTrue(Files.exists(target));
        assertTrue(Files.isDirectory(this.blob("directory")));
        for (final var resource : resources) {
            this.assertFirstUse(resource, resource.key().path());
        }
    }

    /** Such as under a volume that is not mounted, or one that holds only what is cut short. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void indexWithoutAnyOfItsFilesStopsTheStartAndDeletesNothing(final boolean cutShort) throws IOException {
        final var before = this.open();
        final var file = store(before, resource("a"), "aaaa").file();
        if (cutShort) {
            Files.writeString(file, "a");
        } else {
            Files.delete(file);
        }
        Files.createFile(this.staged());
        Files.writeString(this.blob("unlisted"), "unlisted");
        this.assertRefused(UNMOUNTED);
    }

    /** Creates the directory layout, as a store with another database leaves it. */
    private void openWithAnotherIndex() throws IOException {
        BlobStore.open(this.root, new InMemoryCacheIndex(), BlobStoreTest.ROOMY);
    }

    /** No store was ever opened with this database, and a refused start does not change that. */
    @Test
    void filesWithAnEmptyDatabaseStopTheStartAndDeleteNothing() throws IOException {
        this.openWithAnotherIndex();
        Files.createFile(this.staged());
        Files.writeString(this.blob("unknown"), "unknown");
        this.assertRefused(BLANK);
        this.assertRefused(BLANK);
        assertTrue(this.index.isBlank());
    }

    private void assertRefused(final String message) throws IOException {
        final var listing = this.listing();
        final var contents = List.copyOf(this.index.contents(Optional.empty()).entrySet());
        final var blank = this.index.isBlank();
        final var steps = new RecordingSteps(this.root, this.index, step -> {
        });
        final var refusal =
                assertThrows(IOException.class, () -> BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, steps));
        assertEquals(message, refusal.getMessage());
        assertEquals(List.of(), steps.steps());
        assertEquals(listing, this.listing());
        assertEquals(contents, List.copyOf(this.index.contents(Optional.empty()).entrySet()));
        assertEquals(blank, this.index.isBlank());
    }

    /** Such as a mount point without its volume, or a volume that holds only a part of the store. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void refusedStartCreatesNoLayout(final boolean someShards) throws IOException {
        this.index.publish(resource("a").key(),
                new CacheEntry(digest("aaaa"), 4, Verification.UNVERIFIED, Optional.empty(), Instant.now()));
        if (someShards) {
            Files.createDirectories(this.root.resolve("blobs/00"));
            Files.createDirectory(this.root.resolve("blobs/ff"));
        }
        this.assertRefused(UNMOUNTED);
    }

    /** It may hold all the content, so it must not pass for an empty one. */
    @Test
    void directoryThatCannotBeLookedIntoIsAnError() throws IOException {
        store(this.open(), resource("a"), "aaaa");
        final var blobs = this.root.resolve("blobs");
        final var permissions = Files.getPosixFilePermissions(blobs);
        Files.setPosixFilePermissions(blobs, Set.of());
        try {
            assumeFalse(Files.isReadable(blobs), "root may read any directory");
            assertThrows(AccessDeniedException.class, this::open);
        } finally {
            Files.setPosixFilePermissions(blobs, permissions);
        }
        assertEquals(new Recovered(0, 0, 0), this.open().recovered());
    }

    /** A link to itself, which no user may follow. */
    @Test
    void directoryThatCannotBeLookedAtIsAnErrorForRootToo() throws IOException {
        final var staging = this.root.resolve("staging");
        Files.createSymbolicLink(staging, staging);
        assertThrows(FileSystemException.class, this::open);
        assertTrue(this.index.isBlank());
    }

    @Test
    void filesWithoutEntryAreDeletedAndCounted() throws IOException {
        this.index.claimFirstUse(resource("a").key(), digest("aaaa"));
        this.open();
        Files.writeString(this.blob("aaaa"), "aaaa");
        Files.writeString(this.blob("bbbb"), "bbbb");
        Files.createFile(this.staged());
        assertEquals(new Recovered(1, 2, 0), this.open().recovered());
        this.assertConsistent();
        this.assertFirstUse(resource("a"), "aaaa");
    }

    @Test
    void filesOfOthersStay() throws IOException {
        this.openWithAnotherIndex();
        final var name = digest("other").hex();
        final var shard = BlobStore.shard(this.root.resolve("blobs"), digest("other"));
        final var target = Files.writeString(this.root.resolve("target"), "target");
        Files.createFile(this.root.resolve("staging/leftover"));
        Files.createFile(this.root.resolve("staging/1-1-1-1-1"));
        Files.createFile(this.root.resolve("staging").resolve(UUID.randomUUID() + ".part"));
        Files.createDirectory(this.staged());
        Files.createSymbolicLink(this.staged(), target);
        Files.createFile(this.root.resolve("blobs").resolve(name));
        Files.createFile(shard.resolve("lost+found"));
        Files.createFile(shard.resolveSibling(name.startsWith("00") ? "01" : "00").resolve(name));
        Files.createFile(shard.resolve(name.substring(0, 2) + "A".repeat(62)));
        Files.createDirectory(this.blob("other"));
        Files.createSymbolicLink(this.blob("link"), target);
        final var listing = this.listing();
        // No store was opened with this index, so that any of these, taken for content, would stop the start.
        assertEquals(new Recovered(0, 0, 0), this.open().recovered());
        assertEquals(listing, this.listing());
    }

    @Test
    void secondStartFindsNothingToDo() throws IOException {
        final var before = this.open();
        store(before, resource("a"), "aaaa");
        Files.delete(store(before, resource("b"), "bbbb").file());
        Files.createFile(this.staged());
        assertEquals(new Recovered(1, 0, 1), this.open().recovered());
        final var listing = this.listing();
        assertEquals(new Recovered(0, 0, 0), this.open().recovered());
        assertEquals(listing, this.listing());
        this.assertConsistent();
    }
}
