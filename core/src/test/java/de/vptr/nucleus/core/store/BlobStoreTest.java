package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;

class BlobStoreTest {

    private static final ResourceKey KEY = new ResourceKey("releases", "https://upstream.example", "a/b.jar");
    private static final byte[] CONTENT = { 1, 2, 3 };

    private final InMemoryCacheIndex index = new InMemoryCacheIndex();

    @TempDir
    private Path root;

    private static StoredBlob store(final BlobStore store) throws IOException {
        try (var staged = store.stage(new Resource(KEY, true, Verification.UNVERIFIED), Set.of())) {
            staged.write(CONTENT, 0, CONTENT.length);
            return staged.publish();
        }
    }

    @Test
    void openCreatesEveryShardAndMakesTheLayoutDurable() throws IOException {
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            try (var shards = Files.list(this.root.resolve("blobs"))) {
                assertEquals(256, shards.count());
            }
        });
        BlobStore.open(this.root, steps, steps);
        assertEquals(List.of("sync directory /blobs", "sync directory /"), steps.steps());
        assertTrue(Files.isDirectory(this.root.resolve("blobs/00")));
        assertTrue(Files.isDirectory(this.root.resolve("blobs/ff")));
    }

    @Test
    void reopeningKeepsBlobsAndLeftoverFiles() throws IOException {
        final var stored = store(BlobStore.open(this.root, this.index));
        final var leftover = Files.createFile(this.root.resolve("tmp/leftover"));
        assertEquals(Optional.of(stored), BlobStore.open(this.root, this.index).find(KEY));
        assertTrue(Files.exists(leftover));
    }

    @Test
    void missingFileIsNotFoundUntilTheNextPublication() throws IOException {
        final var store = BlobStore.open(this.root, this.index);
        assertEquals(Optional.empty(), store.find(KEY));
        final var stored = store(store);
        Files.delete(stored.file());
        assertEquals(Optional.empty(), store.find(KEY));
        store(store);
        assertEquals(Optional.of(stored), store.find(KEY));
        assertArrayEquals(CONTENT, Files.readAllBytes(stored.file()));
    }

    @Test
    void levelBelowTheMinimumIsRefusedWithoutCreatingFiles() throws IOException {
        final var store = BlobStore.open(this.root, this.index);
        final var sha1 = new Digest(DigestAlgorithm.SHA1, "00".repeat(20));
        final var strict = new Resource(KEY, true, Verification.VERIFIED);
        final var failure = assertThrows(UntrustedContentException.class, () -> store.stage(strict, Set.of(sha1)));
        assertEquals("The content must be VERIFIED but would be CORRUPTION_CHECKED, going by the digests advertised, ["
                + sha1 + "], for " + KEY, failure.getMessage());
        try (var staged = Files.list(this.root.resolve("tmp"))) {
            assertEquals(0, staged.count());
        }
    }
}
