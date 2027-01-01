package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;

@Timeout(10)
class StagedBlobTest {

    private static final Digest ABC =
            new Digest(DigestAlgorithm.SHA256, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    private static final Digest ABD =
            new Digest(DigestAlgorithm.SHA256, "a52d159f262b2c6ddb724a61840befc36eb30c88877a4030b65cbe86298449c9");
    private static final String ABC_SHARD = "blobs/ba";
    private static final String ABC_FILE = ABC_SHARD + "/" + ABC.hex();

    private static final Resource JAR = new Resource(new ResourceKey("releases", "https://upstream.example", "a/b.jar"),
            Optional.empty(), Verification.UNVERIFIED);
    private static final Resource MIRRORED_JAR = new Resource(
            new ResourceKey("releases", "https://other.example", "a/b.jar"), Optional.empty(), Verification.UNVERIFIED);
    private static final Resource METADATA =
            new Resource(new ResourceKey("releases", "https://upstream.example", "a/metadata.xml"),
                    BlobStoreTest.CHANGING, Verification.UNVERIFIED);

    private final InMemoryCacheIndex index = new InMemoryCacheIndex();

    /** The content a step's action reads, once there is any. */
    private final CompletableFuture<StagedBlob> publishing = new CompletableFuture<>();

    @TempDir
    private Path root;

    private static void write(final StagedBlob staged, final String text) throws IOException {
        final var padded = ("-" + text + "-").getBytes(StandardCharsets.US_ASCII);
        staged.write(padded, 1, text.length());
    }

    private static StoredBlob store(final BlobStore store, final Resource resource, final String text,
            final Digest... advertised) throws IOException {
        try (var staged = store.stage(resource, Set.of(advertised), Optional.empty())) {
            write(staged, text);
            return staged.publish(Optional.empty());
        }
    }

    private static String readRest(final FileChannel channel) throws IOException {
        return new String(Channels.newInputStream(channel).readAllBytes(), StandardCharsets.US_ASCII);
    }

    private static String readAll(final StagedBlob staged) throws IOException {
        try (var channel = staged.openReader()) {
            return readRest(channel);
        }
    }

    private BlobStore open() throws IOException {
        return BlobStore.open(this.root, this.index, BlobStoreTest.ROOMY, BlobStoreTest.NO_RULES);
    }

    private List<Path> filesIn(final String directory) throws IOException {
        try (var files = Files.walk(this.root.resolve(directory))) {
            return files.filter(Files::isRegularFile).toList();
        }
    }

    @Test
    void publicationTakesItsStepsInOrder() throws IOException {
        final var steps = new RecordingSteps(this.root, this.index, step -> {
        });
        final var store = BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, BlobStoreTest.NO_RULES, steps);
        final var opening = steps.steps().size();
        final var stored = store(store, JAR, "abc", ABC);
        assertEquals(new StoredBlob(
                new CacheEntry(ABC, 3, Verification.VERIFIED, Optional.empty(), stored.entry().fetchedAt()),
                this.root.resolve(ABC_FILE), Freshness.Currency.CURRENT), stored);
        assertEquals(Optional.of(stored), store.find(JAR));
        assertEquals("abc", Files.readString(stored.file()));
        final var publication = List.of("claim " + ABC, "sync file of 3", "rename to " + ABC_FILE,
                "sync directory /" + ABC_SHARD, "commit " + ABC);
        assertEquals(publication, steps.steps().subList(opening, steps.steps().size()));
        store(store, JAR, "abc", ABC);
        assertEquals(publication, steps.steps().subList(opening + publication.size(), steps.steps().size()),
                "a blob that exists is replaced all the same");
    }

    @Test
    void deniedContentFoundAtTheEndClaimsNothingAndNeverReachesTheBlobs() throws IOException {
        final var steps = new RecordingSteps(this.root, this.index, step -> {
        });
        final var store =
                BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, new DenyRules(Set.of(ABC), Map.of()), steps);
        final var opening = steps.steps().size();
        try (var staged = store.stage(JAR, Set.of(), Optional.empty())) {
            write(staged, "abc");
            assertEquals(ABC.toString(),
                    assertThrows(DeniedException.class, () -> staged.publish(Optional.empty())).rule());
        }
        assertEquals(List.of(), steps.steps().subList(opening, steps.steps().size()));
        assertEquals(List.of(), this.filesIn("staging"));
        assertEquals(List.of(), this.filesIn("blobs"));
        // Nothing was claimed, so the path is free for other content.
        assertEquals(ABD, store(store, JAR, "abd").entry().sha256());
    }

    /** The state before {@code close} is what a crash at that step leaves; {@code close} may remove only the file. */
    @ParameterizedTest
    @CsvSource({ "claim, true, false, false", "sync file, true, true, false", "rename, true, true, false",
            "sync directory /blobs/, false, true, true", "commit, false, true, true" })
    void failedStepLeavesOnlyWhatRecoveryExpects(final String failing, final boolean staged, final boolean claimed,
            final boolean blob) throws IOException {
        final var cause = new IOException(failing);
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith(failing)) {
                throw cause;
            }
        });
        try (var content = BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, BlobStoreTest.NO_RULES, steps)
                .stage(JAR, Set.of(), Optional.empty())) {
            write(content, "abc");
            assertSame(cause, assertThrows(IOException.class, () -> content.publish(Optional.empty())));
            assertEquals(staged ? 1 : 0, this.filesIn("staging").size());
            assertThrows(IllegalStateException.class, () -> content.publish(Optional.empty()));
        }
        assertEquals(List.of(), this.filesIn("staging"));
        assertEquals(blob ? List.of(this.root.resolve(ABC_FILE)) : List.of(), this.filesIn("blobs"));
        assertEquals(Optional.empty(), this.index.find(JAR.key()));
        assertEquals(claimed ? ABC : ABD, this.index.claimFirstUse(JAR.key(), ABD));
    }

    @Test
    void mismatchLeavesNothingBehind() throws IOException {
        final var store = this.open();
        assertThrows(UntrustedContentException.class, () -> store(store, JAR, "abd", ABC));
        assertEquals(List.of(), this.filesIn(""));
        assertEquals(Optional.empty(), store.find(JAR));
        assertEquals(ABC, store(store, JAR, "abc", ABC).entry().sha256(), "refused content must not claim");
    }

    @Test
    void changedContentIsRefusedWhicheverUpstreamOffersIt() throws IOException {
        final var store = this.open();
        final var first = store(store, JAR, "abc");
        final var failure = assertThrows(UntrustedContentException.class, () -> store(store, MIRRORED_JAR, "abd", ABD));
        assertEquals("The content on record is " + ABC + ", but " + ABD + " was now offered, for an immutable resource",
                failure.getMessage());
        assertEquals(List.of(first.file()), this.filesIn(""));
        assertEquals(Optional.of(first), store.find(JAR));
        assertEquals(Optional.empty(), store.find(MIRRORED_JAR));
    }

    @Test
    void changedContentIsRefusedAfterEviction() throws IOException {
        final var store = this.open();
        final var first = store(store, JAR, "abc");
        this.index.evict(JAR.key());
        Files.delete(first.file());
        assertThrows(UntrustedContentException.class, () -> store(store, JAR, "abd"));
        assertEquals(List.of(), this.filesIn(""));
        assertEquals(first.file(), store(store, JAR, "abc").file());
    }

    @Test
    void mutableResourceTakesNewContentWithoutClaiming() throws IOException {
        final var steps = new RecordingSteps(this.root, this.index, step -> {
        });
        final var store = BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, BlobStoreTest.NO_RULES, steps);
        final var first = store(store, METADATA, "abc");
        final var second = store(store, METADATA, "abd");
        assertEquals(Optional.of(second), store.find(METADATA));
        assertTrue(Files.exists(first.file()), "another resource may share the replaced content");
        assertTrue(steps.steps().stream().noneMatch(step -> step.startsWith("claim")));
    }

    @Test
    void equalContentIsStoredOnceForTwoResources() throws IOException {
        final var store = this.open();
        final var first = store(store, JAR, "abc");
        final var second = store(store, METADATA, "abc", ABC);
        assertEquals(List.of(first.file()), this.filesIn(""));
        assertEquals(Optional.of(first), store.find(JAR));
        assertEquals(Optional.of(second), store.find(METADATA));
        assertNotEquals(first.entry().verification(), second.entry().verification(),
                "each resource keeps its own verification level");
    }

    @Test
    void readersFollowTheContentAcrossPublicationAndClose() throws IOException {
        final var staged = this.open().stage(JAR, Set.of(), Optional.empty());
        try (var early = staged.openReader()) {
            assertEquals(0, staged.size());
            write(staged, "ab");
            assertEquals(2, staged.size());
            assertEquals("ab", readRest(early));
            write(staged, "c");
            staged.publish(Optional.empty());
            staged.close();
            assertEquals("c", readRest(early));
            assertEquals("abc", readAll(staged));
        }
    }

    /** The rename is left out: it makes readers wait, see the next test. */
    @Test
    void anotherThreadCanOpenTheContentDuringEachStep() throws IOException {
        final var read = new ArrayList<String>();
        final var steps = new RecordingSteps(this.root, this.index, step -> {
            if (this.publishing.isDone() && !step.startsWith("rename")) {
                final var reading = new FutureTask<>(() -> readAll(this.publishing.join()));
                CompletableFuture.runAsync(reading).orTimeout(5, TimeUnit.SECONDS).join();
                read.add(reading.resultNow());
            }
        });
        try (var staged = BlobStore.open(this.root, steps, BlobStoreTest.ROOMY, BlobStoreTest.NO_RULES, steps)
                .stage(JAR, Set.of(), Optional.empty())) {
            write(staged, "abc");
            this.publishing.complete(staged);
            staged.publish(Optional.empty());
        }
        assertEquals(Collections.nCopies(4, "abc"), read);
    }

    /** The reader starts after the file moved and before the store knows: only waiting gets it the right path. */
    @Test
    void readerOpenedDuringTheRenameWaitsForTheNewPath() throws Exception {
        final var reading = new FutureTask<>(() -> readAll(this.publishing.join()));
        final var files = new FileOps() {
            @Override
            void rename(final Path source, final Path target) throws IOException {
                super.rename(source, target);
                SpaceTest.awaitParked(Thread.ofVirtual().start(reading));
            }
        };
        try (var staged = BlobStore.open(this.root, this.index, BlobStoreTest.ROOMY, BlobStoreTest.NO_RULES, files)
                .stage(JAR, Set.of(), Optional.empty())) {
            write(staged, "abc");
            this.publishing.complete(staged);
            staged.publish(Optional.empty());
            assertEquals("abc", reading.get());
        }
    }

    @Test
    void publishedContentIsFinal() throws IOException {
        try (var staged = this.open().stage(JAR, Set.of(), Optional.empty())) {
            write(staged, "abc");
            final var stored = staged.publish(Optional.empty());
            assertThrows(IllegalStateException.class, () -> staged.publish(Optional.empty()));
            assertThrows(IllegalStateException.class, () -> write(staged, "d"));
            assertEquals("abc", Files.readString(stored.file()));
        }
    }

    @Test
    void closedContentIsGone() throws IOException {
        final var staged = this.open().stage(JAR, Set.of(), Optional.empty());
        write(staged, "abc");
        staged.close();
        staged.close();
        assertEquals(List.of(), this.filesIn(""));
        assertThrows(IllegalStateException.class, () -> write(staged, "d"));
        assertThrows(IllegalStateException.class, () -> staged.publish(Optional.empty()));
        assertThrows(IOException.class, staged::openReader);
    }

    @Test
    void failedWriteLeavesNothingToPublish() throws IOException {
        try (var staged = this.open().stage(JAR, Set.of(), Optional.empty())) {
            write(staged, "ab");
            Thread.currentThread().interrupt();
            assertThrows(ClosedByInterruptException.class, () -> write(staged, "c"));
            assertTrue(Thread.interrupted());
            assertEquals(2, staged.size());
            assertThrows(IllegalStateException.class, () -> staged.publish(Optional.empty()));
        }
        assertEquals(ABC, this.index.claimFirstUse(JAR.key(), ABC));
    }
}
