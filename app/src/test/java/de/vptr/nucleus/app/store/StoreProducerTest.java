package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import javax.sql.DataSource;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import de.vptr.nucleus.app.fill.LogCapture;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Store;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.Catalog;
import de.vptr.nucleus.core.store.CatalogIndex;
import de.vptr.nucleus.core.store.DeniedException;
import de.vptr.nucleus.core.store.Recovered;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StoreFullException;
import de.vptr.nucleus.core.store.StoredBlob;
import io.quarkus.test.junit.QuarkusTest;

/** Opening a store drops the entries whose files are elsewhere, so the shared tables are emptied around each test. */
@QuarkusTest
@Timeout(10)
class StoreProducerTest {

    private static final long MIB = 1L << 20;
    private static final Digest DENIED = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
    private static final String REMOVED = " Opening the store removed %d temporary files, %d files that no entry "
            + "referred to, and the entries of %d contents whose file was missing or of another size";

    @Inject
    CacheIndex index;

    @Inject
    DataSource dataSource;

    @Inject
    CatalogIndex catalogIndex;

    @Inject
    Catalog catalog;

    @TempDir
    private Path root;

    /** The one whose store is open, so that it holds its lock. */
    private StoreProducer producer = new StoreProducer(new StoreThreads());

    @BeforeEach
    @AfterEach
    void emptyTables() throws SQLException {
        IndexTables.empty(this.dataSource);
    }

    @AfterEach
    void releaseLock() throws IOException {
        this.producer.release();
    }

    @Test
    void startRecoversTheConfiguredStore() throws IOException {
        try (var log = new LogCapture(Level.INFO)) {
            log.setFilter(entry -> StoreProducer.class.getName().equals(entry.getLoggerName()));
            final var store = this.open(MIB);
            assertEquals(List.of(), log.entries());

            final var leftover = Files.createFile(this.root.resolve("staging").resolve(UUID.randomUUID().toString()));
            assertEquals(new Recovered(1, 0, 0), this.producer.recovered(this.open(MIB)));
            assertFalse(Files.exists(leftover));
            assertEquals(List.of("INFO" + REMOVED.formatted(1, 0, 0)), log.entries());

            // One content stays intact, or the store would refuse to open.
            publish(store, "intact");
            Files.delete(publish(store, "lost").file());
            log.entries().clear();
            this.open(MIB);
            assertEquals(List.of("WARN" + REMOVED.formatted(0, 0, 1)), log.entries());
        }
    }

    @Test
    void limitsComeFromTheConfiguration() throws IOException {
        final var store = this.open(2 * MIB);
        assertDoesNotThrow(() -> expect(store, "limited", MIB));
        assertEquals("The content takes 1048577 bytes, more than a quota allows",
                assertThrows(IOException.class, () -> expect(store, "limited", MIB + 1)).getMessage());
        assertDoesNotThrow(() -> expect(store, "other", 2 * MIB));
        assertEquals("The content takes 2097153 bytes, more than a quota allows",
                assertThrows(IOException.class, () -> expect(store, "other", 2 * MIB + 1)).getMessage());

        // No disk has this much free, so the refusal names what is to stay free.
        final var unlimited = this.open(Long.MAX_VALUE);
        assertEquals("Taking 4611686018427387904 more bytes would leave less than 1073741824 bytes of disk free",
                assertThrows(StoreFullException.class, () -> expect(unlimited, "other", 1L << 62)).getMessage());
    }

    @Test
    void denyRulesComeFromTheConfiguration() throws IOException {
        final var store = this.open(MIB);
        assertEquals("denied",
                assertThrows(DeniedException.class, () -> store.find(resource("limited", "denied/a"))).rule());
        assertDoesNotThrow(() -> store.find(resource("other", "denied/a")));
        assertEquals(DENIED.toString(),
                assertThrows(DeniedException.class, () -> store.stage(resource("other", "a"), Set.of(DENIED))).rule());
    }

    @Test
    void catalogMarksWhatTheConfigurationDenies() throws IOException {
        this.index.publish(new ResourceKey("limited", "https://upstream.example", "denied/a"),
                new CacheEntry(DENIED, 1, Verification.UNVERIFIED, Optional.empty(), Instant.EPOCH));
        final var catalog =
                this.producer.catalog(this.catalogIndex, this.producer.denyRules(this.config(this.root, MIB)));
        final var rows = catalog.children("limited", "https://upstream.example", "", Optional.empty(), 1).rows();
        assertEquals(List.of(Optional.of("denied")), rows.stream().map(Catalog.Row::deniedBy).toList());
    }

    /** The application's own, which the pages of the web UI are to use. */
    @Test
    void catalogCanBeInjected() throws IOException {
        assertEquals(0, this.catalog.stored());
    }

    @Test
    void lockOutlastsTheFills() throws Exception {
        final var threads = new StoreThreads();
        this.producer = new StoreProducer(threads);
        this.start(this.producer, this.config(this.root, MIB));
        final var end = new CompletableFuture<Void>();
        threads.execute(end::join);
        this.producer.release();
        this.assertLocked();

        end.complete(null);
        threads.end();
        this.producer.release();
        assertDoesNotThrow(() -> this.open(MIB));
    }

    /**
     * As at a stop: the fills are interrupted, and one that does not end by the limit keeps the lock, also once the
     * producer is gone and collected. The lock then stays until this JVM ends.
     */
    @Test
    @Timeout(40)
    @SuppressWarnings("PMD.DoNotCallGarbageCollectionExplicitly") // a collection is what must not free the lock
    void lockStaysWithFillThatDoesNotEnd() throws Exception {
        final var end = new CompletableFuture<Void>();
        try {
            final var producer = this.stopWithFill(end);
            while (!producer.refersTo(null)) {
                System.gc();
            }
            final var other = this.holder();
            other.getOutputStream().close();
            final var said = new String(other.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(said.contains(LockHolder.REFUSED), said);
        } finally {
            end.complete(null);
        }
    }

    @Test
    @Timeout(40)
    void anotherProcessKeepsTheStoreToItselfUntilItDies() throws Exception {
        final var leftover = this.root.resolve("staging").resolve(UUID.randomUUID().toString());
        Files.createDirectory(leftover.getParent());
        Files.createFile(leftover);
        final var holder = this.holder();
        try {
            final var held = CompletableFuture
                    .supplyAsync(() -> holder.inputReader().lines().anyMatch(line -> line.endsWith(LockHolder.LOCKED)));
            assertTrue(held.get(20, TimeUnit.SECONDS));
            final var listing = this.listing();
            assertEquals("Another nucleus uses the store directory. Stop it first: see \"One nucleus per store\" in "
                    + "docs/operations.md", assertThrows(IOException.class, () -> this.open(MIB)).getMessage());
            assertEquals(listing, this.listing());
            assertTrue(holder.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
            this.open(MIB);
            assertFalse(Files.exists(leftover));
            // Still held after opening.
            this.assertLocked();
        } finally {
            holder.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void missingDirectoryIsNotCreated() throws IOException {
        this.assertUnusable(this.root.resolve("absent"), "NoSuchFileException");
    }

    @Test
    void fileInPlaceOfTheDirectoryStopsTheStart() throws IOException {
        this.assertUnusable(Files.createFile(this.root.resolve("file")), "FileSystemException");
    }

    @Test
    void directoryThatCannotBeWrittenStopsTheStart() throws IOException {
        final var directory = Files.createDirectory(this.root.resolve("read-only"));
        final var permissions = Files.getPosixFilePermissions(directory);
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(directory), "root may write to any directory");
            this.assertUnusable(directory, "AccessDeniedException");
        } finally {
            Files.setPosixFilePermissions(directory, permissions);
        }
    }

    @Test
    void storeThatRefusedToOpenIsNotKeptLocked() throws IOException, SQLException {
        Files.delete(publish(this.open(MIB), "lost").file());
        this.producer.release();
        // Kept, so that nothing but the producer itself can have freed its lock.
        final var refused = new StoreProducer(new StoreThreads());
        assertThrows(IOException.class, () -> this.start(refused, this.config(this.root, MIB)));
        IndexTables.empty(this.dataSource);
        assertDoesNotThrow(() -> this.open(MIB));
        refused.release();
    }

    /** Stops a store with a fill that ignores the interrupt until the given end, and keeps nothing of its producer. */
    private WeakReference<StoreProducer> stopWithFill(final CompletableFuture<Void> end) throws Exception {
        final var threads = new StoreThreads(Duration.ofMillis(100));
        final var stopped = new StoreProducer(threads);
        this.start(stopped, this.config(this.root, MIB));
        threads.execute(end::join);
        threads.end();
        stopped.release();
        return new WeakReference<>(stopped);
    }

    /** Another process that tries to lock the store's directory. */
    private Process holder() throws IOException {
        return new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-Dorg.jboss.logging.provider=jdk", "-cp", System.getProperty("java.class.path"),
                LockHolder.class.getName(), this.root.resolve("lock").toString()).redirectErrorStream(true).start();
    }

    /** The failed attempt frees the lock for other processes, so a test that needs them kept out calls this last. */
    private void assertLocked() {
        assertThrows(OverlappingFileLockException.class,
                () -> this.start(new StoreProducer(new StoreThreads()), this.config(this.root, MIB)));
    }

    /** The message names the kind of failure and no path, which might be a secret in the wrong place. */
    private void assertUnusable(final Path directory, final String failure) throws IOException {
        final var listing = this.listing();
        final var refusal = assertThrows(IOException.class,
                () -> this.start(new StoreProducer(new StoreThreads()), this.config(directory, MIB)));
        assertEquals("store.directory: must be an existing directory in which nucleus can create and lock a file ("
                + failure + ")", refusal.getMessage());
        final var trace = new StringWriter();
        refusal.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().contains(this.root.toString()), trace::toString);
        assertEquals(listing, this.listing());
    }

    private List<Path> listing() throws IOException {
        try (var paths = Files.walk(this.root)) {
            return paths.sorted().toList();
        }
    }

    /** A configuration in which the repository {@code limited} may take 1 MiB and has a denied path. */
    private NucleusConfig config(final Path directory, final long quota) {
        return new NucleusConfig(
                List.of(repository("limited", Optional.of(MIB), Set.of("denied")),
                        repository("other", Optional.empty(), Set.of())),
                List.of(), new Store(directory, quota), Set.of(DENIED), Optional.empty());
    }

    /** Opens the producer's store as the container does, with the deny rules that the producer gives. */
    private BlobStore start(final StoreProducer starting, final NucleusConfig config) throws IOException {
        return starting.store(config, this.index, starting.denyRules(config));
    }

    /** A store under the root, opened after the lock on the one before is released. */
    private BlobStore open(final long quota) throws IOException {
        this.producer.release();
        final var next = new StoreProducer(new StoreThreads());
        final var store = this.start(next, this.config(this.root, quota));
        this.producer = next;
        return store;
    }

    private static Repository repository(final String name, final Optional<Long> quota, final Set<String> deniedPaths) {
        return new Repository(name, Format.MAVEN, URI.create("https://" + name + ".example.org/"),
                Set.of(Repository.ANONYMOUS), List.of(), quota, new Freshness(Duration.ZERO, Duration.ZERO, false),
                deniedPaths);
    }

    /** Takes room for content of this length, and gives it back. */
    private static void expect(final BlobStore store, final String repository, final long length) throws IOException {
        try (var staged = store.stage(resource(repository, "a"), Set.of())) {
            staged.expect(length);
        }
    }

    private static StoredBlob publish(final BlobStore store, final String text) throws IOException {
        try (var staged = store.stage(resource("other", text), Set.of())) {
            final var content = text.getBytes(StandardCharsets.US_ASCII);
            staged.write(content, 0, content.length);
            return staged.publish(Optional.empty());
        }
    }

    private static Resource resource(final String repository, final String path) {
        return new Resource(new ResourceKey(repository, "https://upstream.example", path),
                Optional.of(new Freshness(Duration.ofHours(1), Duration.ZERO, false)), Verification.UNVERIFIED);
    }
}
