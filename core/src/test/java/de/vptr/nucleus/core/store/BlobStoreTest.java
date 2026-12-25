package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;

@Timeout(10)
class BlobStoreTest {

    private static final ResourceKey KEY = new ResourceKey("releases", "https://upstream.example", "a/b.jar");
    private static final Resource JAR = new Resource(KEY, true, Verification.UNVERIFIED);
    private static final byte[] CONTENT = { 1, 2, 3 };

    /** Limits that no test reaches. */
    static final StoreLimits ROOMY = new StoreLimits(Long.MAX_VALUE, Map.of(), 0);

    private final InMemoryCacheIndex index = new InMemoryCacheIndex();

    @TempDir
    private Path root;

    private static StoredBlob store(final BlobStore store) throws IOException {
        try (var staged = store.stage(JAR, Set.of())) {
            staged.write(CONTENT, 0, CONTENT.length);
            return staged.publish(Optional.empty());
        }
    }

    @Test
    void openCreatesEveryShardAndMakesTheLayoutDurable() throws IOException {
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith("sync directory")) {
                try (var shards = Files.list(this.root.resolve("blobs"))) {
                    assertEquals(256, shards.count());
                }
            }
        });
        BlobStore.open(this.root, steps, ROOMY, steps);
        assertEquals(List.of("collect", "sync directory /blobs", "sync directory /", "record opening"), steps.steps());
        assertTrue(Files.isDirectory(this.root.resolve("blobs/00")));
        assertTrue(Files.isDirectory(this.root.resolve("blobs/ff")));
    }

    @Test
    void reopeningKeepsBlobsAndRemovesLeftoverFiles() throws IOException {
        final var stored = store(BlobStore.open(this.root, this.index, ROOMY));
        final var leftover = Files.createFile(this.root.resolve("staging").resolve(UUID.randomUUID().toString()));
        final var store = BlobStore.open(this.root, this.index, ROOMY);
        assertEquals(Optional.of(stored), store.find(JAR));
        assertFalse(Files.exists(leftover));
        assertEquals(new Recovered(1, 0, 0), store.recovered());
    }

    @Test
    void missingFileIsNotFoundUntilTheNextPublication() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY);
        assertEquals(Optional.empty(), store.find(JAR));
        final var stored = store(store);
        Files.delete(stored.file());
        assertEquals(Optional.empty(), store.find(JAR));
        store(store);
        assertEquals(Optional.of(stored), store.find(JAR));
        assertArrayEquals(CONTENT, Files.readAllBytes(stored.file()));
    }

    @Test
    void fileOfAnotherSizeIsNotFound() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY);
        final var stored = store(store);
        for (final var content : List.of(new byte[CONTENT.length - 1], new byte[CONTENT.length + 1])) {
            Files.write(stored.file(), content);
            assertEquals(Optional.empty(), store.find(JAR));
        }
        store(store);
        assertEquals(Optional.of(stored), store.find(JAR));
    }

    /** Only a missing file is a miss: an unreadable store is a failure, not a reason to fetch again. */
    @Test
    void fileThatCannotBeLookedAtIsAnError() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY);
        final var stored = store(store);
        Files.delete(stored.file());
        // A link to itself, which no user may follow.
        Files.createSymbolicLink(stored.file(), stored.file());
        assertThrows(IOException.class, () -> store.find(JAR));
    }

    /** The entry is only passed over, so that it counts again if the minimum is lowered. */
    @Test
    void raisedMinimumHidesWhatWasStoredBelowIt() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY);
        final var stored = store(store);
        final var entry = new CacheEntry(stored.entry().sha256(), CONTENT.length, Verification.CORRUPTION_CHECKED,
                Optional.empty());
        this.index.publish(KEY, entry);
        assertEquals(Optional.empty(), store.find(new Resource(KEY, true, Verification.VERIFIED)));
        final var found = Optional.of(new StoredBlob(entry, stored.file()));
        assertEquals(found, store.find(new Resource(KEY, true, Verification.CORRUPTION_CHECKED)));
        assertEquals(found, store.find(JAR));
    }

    /** Syncing is left out, to fit many replacements into the test; the rename is the real one. */
    @Test
    void contentStaysFoundWhileItIsPublishedAgain() throws Exception {
        final var unsynced = new FileOps() {
            @Override
            void syncFile(final FileChannel channel) {
            }

            @Override
            void syncDirectory(final Path directory) {
            }
        };
        final var store = BlobStore.open(this.root, this.index, ROOMY, unsynced);
        final var found = Optional.of(store(store));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var publisher = executor.submit(() -> {
                for (var round = 0; round < 1000; round++) {
                    store(store);
                }
                return null;
            });
            do {
                assertEquals(found, store.find(JAR));
            } while (!publisher.isDone());
            publisher.get();
        }
    }

    @Test
    void equalContentPublishedAtOnceIsStoredOnce() throws Exception {
        final var store = BlobStore.open(this.root, this.index, ROOMY);
        final var start = new CyclicBarrier(8);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var publications = IntStream.range(0, start.getParties()).mapToObj(i -> executor.submit(() -> {
                start.await();
                return store(store);
            })).toList();
            for (final var publication : publications) {
                publication.get();
            }
        }
        try (var blobs = Files.walk(this.root.resolve("blobs"));
                var staged = Files.list(this.root.resolve("staging"))) {
            assertEquals(1, blobs.filter(Files::isRegularFile).count());
            assertEquals(0, staged.count());
        }
    }

    @Test
    void levelBelowTheMinimumIsRefusedWithoutCreatingFiles() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY);
        final var sha1 = new Digest(DigestAlgorithm.SHA1, "00".repeat(20));
        final var strict = new Resource(KEY, true, Verification.VERIFIED);
        final var failure = assertThrows(UntrustedContentException.class, () -> store.stage(strict, Set.of(sha1)));
        assertEquals("The content must be VERIFIED but would be CORRUPTION_CHECKED, going by the digests advertised, ["
                + sha1 + "]", failure.getMessage());
        try (var staged = Files.list(this.root.resolve("staging"))) {
            assertEquals(0, staged.count());
        }
    }
}
