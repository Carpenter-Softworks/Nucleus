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
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Freshness.Currency;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;

@Timeout(10)
class BlobStoreTest {

    private static final ResourceKey KEY = new ResourceKey("releases", "https://upstream.example", "a/b.jar");
    private static final Resource JAR = new Resource(KEY, Optional.empty(), Verification.UNVERIFIED);
    private static final byte[] CONTENT = { 1, 2, 3 };

    /** For content that can change and stays current for the length of a test. */
    static final Optional<Freshness> CHANGING = Optional.of(new Freshness(Duration.ofHours(1), Duration.ZERO, false));

    /** Limits that no test reaches. */
    static final StoreLimits ROOMY = new StoreLimits(Long.MAX_VALUE, Map.of(), 0);

    static final DenyRules NO_RULES = new DenyRules(Set.of(), Map.of());

    private final InMemoryCacheIndex index = new InMemoryCacheIndex();

    @TempDir
    private Path root;

    private static StoredBlob store(final BlobStore store) throws IOException {
        try (var staged = store.stage(JAR, Set.of(), Optional.empty())) {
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
        BlobStore.open(this.root, steps, ROOMY, NO_RULES, steps);
        assertEquals(List.of("collect", "sync directory /blobs", "sync directory /", "record opening"), steps.steps());
        assertTrue(Files.isDirectory(this.root.resolve("blobs/00")));
        assertTrue(Files.isDirectory(this.root.resolve("blobs/ff")));
    }

    @Test
    void reopeningKeepsBlobsAndRemovesLeftoverFiles() throws IOException {
        final var stored = store(BlobStore.open(this.root, this.index, ROOMY, NO_RULES));
        final var leftover = Files.createFile(this.root.resolve("staging").resolve(UUID.randomUUID().toString()));
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        assertEquals(Optional.of(stored), store.find(JAR));
        assertFalse(Files.exists(leftover));
        assertEquals(new Recovered(1, 0, 0), store.recovered());
        assertEquals(
                "1 temporary files, 0 files that no entry referred to, and the entries of 0 contents whose file was "
                        + "missing or of another size",
                store.recovered().inWords());
    }

    @Test
    void missingFileIsNotFoundUntilTheNextPublication() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        assertEquals(Optional.empty(), store.find(JAR));
        final var stored = store(store);
        Files.delete(stored.file());
        assertEquals(Optional.empty(), store.find(JAR));
        store(store);
        assertEquals(Optional.of(stored.file()), store.find(JAR).map(StoredBlob::file));
        assertArrayEquals(CONTENT, Files.readAllBytes(stored.file()));
    }

    @Test
    void fileOfAnotherSizeIsNotFound() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        final var stored = store(store);
        for (final var content : List.of(new byte[CONTENT.length - 1], new byte[CONTENT.length + 1])) {
            Files.write(stored.file(), content);
            assertEquals(Optional.empty(), store.find(JAR));
        }
        store(store);
        assertEquals(Optional.of(stored.file()), store.find(JAR).map(StoredBlob::file));
    }

    /** Only a missing file is a miss: an unreadable store is a failure, not a reason to fetch again. */
    @Test
    void fileThatCannotBeLookedAtIsAnError() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        final var stored = store(store);
        Files.delete(stored.file());
        // A link to itself, which no user may follow.
        Files.createSymbolicLink(stored.file(), stored.file());
        assertThrows(IOException.class, () -> store.find(JAR));
    }

    /** The entry is only passed over, so that it counts again if the minimum is lowered. */
    @Test
    void raisedMinimumHidesWhatWasStoredBelowIt() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        final var stored = store(store);
        final var entry = new CacheEntry(stored.entry().sha256(), CONTENT.length, Verification.CORRUPTION_CHECKED,
                Optional.empty(), Instant.now());
        this.index.publish(KEY, entry);
        assertEquals(Optional.empty(), store.find(new Resource(KEY, Optional.empty(), Verification.VERIFIED)));
        final var found = Optional.of(new StoredBlob(entry, stored.file(), Currency.CURRENT));
        assertEquals(found, store.find(new Resource(KEY, Optional.empty(), Verification.CORRUPTION_CHECKED)));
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
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES, unsynced);
        final var found = Optional.of(store(store).file());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var publisher = executor.submit(() -> {
                for (var round = 0; round < 1000; round++) {
                    store(store);
                }
                return null;
            });
            do {
                assertEquals(found, store.find(JAR).map(StoredBlob::file));
            } while (!publisher.isDone());
            publisher.get();
        }
    }

    @Test
    void equalContentPublishedAtOnceIsStoredOnce() throws Exception {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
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
    void publicationRecordsWhenItWasFetched() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        final var before = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        final var fetchedAt = store(store).entry().fetchedAt();
        assertFalse(fetchedAt.isBefore(before));
        assertFalse(fetchedAt.isAfter(Instant.now()));
    }

    /** Stored content is found whatever its age. */
    @Test
    void contentThatCanChangeAgesFromCurrentToStaleToExpired() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        final var hour = Duration.ofHours(1);
        final var metadata = new Resource(KEY, Optional.of(new Freshness(hour, hour, false)), Verification.UNVERIFIED);
        store(store);
        for (final var currency : List.of(Currency.CURRENT, Currency.STALE, Currency.EXPIRED)) {
            assertEquals(Optional.of(currency), store.find(metadata).map(StoredBlob::currency));
            this.index.age(KEY, hour);
        }
    }

    @Test
    void contentJustPublishedIsCurrentEvenWithoutAnyTimeToLive() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        final var metadata = new Resource(KEY, Optional.of(new Freshness(Duration.ZERO, Duration.ofHours(1), false)),
                Verification.UNVERIFIED);
        try (var staged = store.stage(metadata, Set.of(), Optional.empty())) {
            assertEquals(Currency.CURRENT, staged.publish(Optional.empty()).currency());
        }
        assertEquals(Optional.of(Currency.STALE), store.find(metadata).map(StoredBlob::currency));
    }

    @Test
    void contentThatNeverChangesIsCurrentAtAnyAge() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        store(store);
        this.index.age(KEY, Duration.ofDays(100_000));
        assertEquals(Optional.of(Currency.CURRENT), store.find(JAR).map(StoredBlob::currency));
    }

    /** No format has such a path. One that gets it has to change this first (ADR-29). */
    @Test
    void pathThatBecomesImmutableKeepsItsCopyAndHasNoFirstUseUntilTheNextFetch() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        try (var staged =
                store.stage(new Resource(KEY, CHANGING, Verification.UNVERIFIED), Set.of(), Optional.empty())) {
            staged.write(CONTENT, 0, CONTENT.length);
            staged.publish(Optional.empty());
        }
        this.index.age(KEY, Duration.ofDays(100_000));
        assertEquals(Optional.of(Currency.CURRENT), store.find(JAR).map(StoredBlob::currency));
        // Other bytes are accepted, and only they are on record afterwards.
        final byte[] later = { 4, 5, 6 };
        try (var staged = store.stage(JAR, Set.of(), Optional.empty())) {
            staged.write(later, 0, later.length);
            final var fetched = staged.publish(Optional.empty()).entry().sha256();
            assertEquals(fetched, this.index.claimFirstUse(KEY, Digest.sha256Of(CONTENT)));
        }
    }

    @Test
    void forgettingRemovesTheEntryAndKeepsTheFileAndTheHistory() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        final var stored = store(store);
        store.forget(KEY);
        assertEquals(Optional.empty(), store.find(JAR));
        assertArrayEquals(CONTENT, Files.readAllBytes(stored.file()));
        final var other = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
        assertEquals(stored.entry().sha256(), this.index.claimFirstUse(KEY, other));
    }

    private BlobStore open(final DenyRules rules) throws IOException {
        return BlobStore.open(this.root, this.index, ROOMY, rules);
    }

    private static DenyRules denying(final Digest... digests) {
        return new DenyRules(Set.of(digests), Map.of());
    }

    private static DenyRules denyingPath(final String path) {
        return new DenyRules(Set.of(), Map.of(KEY.repository(), Set.of(path)));
    }

    /** The index would fail the test if it were read. */
    @Test
    void deniedPathIsRefusedBeforeTheIndexIsRead() throws IOException {
        final var unreadable = new RecordingSteps(this.root, this.index, step -> {
            if (step.startsWith("find ")) {
                throw new IOException("The index was read");
            }
        });
        final var store = BlobStore.open(this.root, unreadable, ROOMY, denyingPath("a"), unreadable);
        final var failure = assertThrows(DeniedException.class, () -> store.find(JAR));
        assertEquals("a", failure.rule());
        assertEquals("A deny rule names a", failure.getMessage());
    }

    /** Neither its level nor a missing file makes it a resource to fetch again. */
    @Test
    void deniedContentThatNeverChangesIsRefused() throws IOException {
        final var stored = store(this.open(NO_RULES));
        final var sha256 = stored.entry().sha256();
        final var store = this.open(denying(sha256));
        final var strict = new Resource(KEY, Optional.empty(), Verification.VERIFIED);
        for (final var resource : List.of(JAR, strict)) {
            assertEquals(sha256.toString(), assertThrows(DeniedException.class, () -> store.find(resource)).rule());
        }
        Files.delete(stored.file());
        assertThrows(DeniedException.class, () -> store.find(JAR));
    }

    @Test
    void deniedContentThatCanChangeIsFoundAsDeniedWhateverItsAge() throws IOException {
        final var hour = Duration.ofHours(1);
        final var metadata = new Resource(KEY, Optional.of(new Freshness(hour, hour, false)), Verification.UNVERIFIED);
        final var stored = store(this.open(NO_RULES));
        final var store = this.open(denying(stored.entry().sha256()));
        for (var age = 0; age < 3; age++) {
            assertEquals(Optional.of(Currency.DENIED), store.find(metadata).map(StoredBlob::currency));
            this.index.age(KEY, hour);
        }
        // Level and file count as for any content.
        assertEquals(Optional.empty(), store.find(new Resource(KEY, metadata.freshness(), Verification.VERIFIED)));
        Files.delete(stored.file());
        assertEquals(Optional.empty(), store.find(metadata));
    }

    @Test
    void storedContentIsFoundAgainWithoutTheRule() throws IOException {
        final var stored = store(this.open(NO_RULES));
        for (final var rules : List.of(denying(stored.entry().sha256()), denyingPath(KEY.path()))) {
            assertThrows(DeniedException.class, () -> this.open(rules).find(JAR));
            assertEquals(Optional.of(stored), this.open(NO_RULES).find(JAR));
        }
    }

    /** Also where the level would be refused. */
    @Test
    void deniedPathOrAdvertisedDigestIsNotStaged() throws IOException {
        final var sha256 = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
        final var strict = new Resource(KEY, Optional.empty(), Verification.VERIFIED);
        final var byPath = this.open(denyingPath(KEY.path()));
        assertEquals(KEY.path(),
                assertThrows(DeniedException.class, () -> byPath.stage(strict, Set.of(), Optional.empty())).rule());
        final var byDigest = this.open(denying(sha256));
        assertEquals(sha256.toString(),
                assertThrows(DeniedException.class, () -> byDigest.stage(JAR, Set.of(sha256), Optional.empty()))
                        .rule());
        try (var staged = Files.list(this.root.resolve("staging"))) {
            assertEquals(0, staged.count());
        }
    }

    /** Values of one algorithm are alternatives, and one of another is a further check. */
    @Test
    void digestsAreRefusedBeforeTheDownloadOnlyIfRulesNameEverySha256() throws IOException {
        final var denied = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
        final var alsoDenied = new Digest(DigestAlgorithm.SHA256, "11".repeat(32));
        final var other = new Digest(DigestAlgorithm.SHA256, "22".repeat(32));
        final var sha512 = new Digest(DigestAlgorithm.SHA512, "33".repeat(64));
        final var store = this.open(denying(denied, alsoDenied));
        for (final var advertised : List.of(Set.of(denied, alsoDenied), Set.of(denied, sha512))) {
            assertThrows(DeniedException.class, () -> store.stage(JAR, advertised, Optional.empty()));
        }
        for (final var advertised : List.of(Set.of(denied, other), Set.of(sha512))) {
            store.stage(JAR, advertised, Optional.empty()).close();
        }
    }

    @Test
    void deniedEmbeddedDigestIsNotStaged() throws IOException {
        final var embedded = Digest.sha256Of(new byte[] { 4 });
        final var store = this.open(denying(embedded));
        final var failure =
                assertThrows(DeniedException.class, () -> store.stage(JAR, Set.of(), Optional.of(embedded)));
        assertEquals(embedded.toString(), failure.rule());
        try (var staged = Files.list(this.root.resolve("staging"))) {
            assertEquals(0, staged.count());
        }
    }

    private StoredBlob storeEmbedding(final Digest embedded) throws IOException {
        try (var staged = this.open(NO_RULES).stage(JAR, Set.of(), Optional.of(embedded))) {
            staged.write(CONTENT, 0, CONTENT.length);
            return staged.publish(Optional.empty());
        }
    }

    @Test
    void contentThatNeverChangesIsRefusedForItsDeniedEmbeddedDigest() throws IOException {
        final var embedded = Digest.sha256Of(new byte[] { 4 });
        this.storeEmbedding(embedded);
        final var store = this.open(denying(embedded));
        assertEquals(embedded.toString(), assertThrows(DeniedException.class, () -> store.find(JAR)).rule());
    }

    @Test
    void contentThatCanChangeIsFoundAsDeniedForItsEmbeddedDigest() throws IOException {
        final var embedded = Digest.sha256Of(new byte[] { 4 });
        this.storeEmbedding(embedded);
        final var store = this.open(denying(embedded));
        final var found = store.find(new Resource(KEY, CHANGING, Verification.UNVERIFIED)).orElseThrow();
        assertEquals(Currency.DENIED, found.currency());
        assertEquals(embedded.toString(), store.denial(found).rule());
    }

    @Test
    void denialNamesTheContentsOwnDigestWhereThatOneIsDenied() throws IOException {
        final var stored = this.storeEmbedding(Digest.sha256Of(new byte[] { 4 }));
        final var sha256 = stored.entry().sha256();
        assertEquals(sha256.toString(), this.open(denying(sha256)).denial(stored).rule());
    }

    @Test
    void levelBelowTheMinimumIsRefusedWithoutCreatingFiles() throws IOException {
        final var store = BlobStore.open(this.root, this.index, ROOMY, NO_RULES);
        final var sha1 = new Digest(DigestAlgorithm.SHA1, "00".repeat(20));
        final var strict = new Resource(KEY, Optional.empty(), Verification.VERIFIED);
        final var failure = assertThrows(UntrustedContentException.class,
                () -> store.stage(strict, Set.of(sha1), Optional.empty()));
        assertEquals("The content must be VERIFIED but would be CORRUPTION_CHECKED, going by the digests advertised, ["
                + sha1 + "]", failure.getMessage());
        try (var staged = Files.list(this.root.resolve("staging"))) {
            assertEquals(0, staged.count());
        }
    }
}
