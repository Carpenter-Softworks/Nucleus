package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Store;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;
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
    private static final String REMOVED = " Opening the store removed %d temporary files, %d files that no entry "
            + "referred to, and the entries of %d contents whose file was missing or of another size";

    @Inject
    CacheIndex index;

    @Inject
    DataSource dataSource;

    @TempDir
    private Path root;

    @BeforeEach
    @AfterEach
    void emptyTables() throws SQLException {
        IndexTables.empty(this.dataSource);
    }

    @Test
    void startRecoversTheConfiguredStore() throws IOException {
        try (var log = new LogCapture(Level.INFO)) {
            final var store = this.open(MIB);
            assertEquals(List.of(), log.entries());

            final var leftover = Files.createFile(this.root.resolve("tmp").resolve(UUID.randomUUID().toString()));
            this.open(MIB);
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

    /** A store under the root, in which the repository {@code limited} may take 1 MiB. */
    private BlobStore open(final long quota) throws IOException {
        final var config = new NucleusConfig(
                List.of(repository("limited", Optional.of(MIB)), repository("other", Optional.empty())),
                new Store(this.root, quota));
        return new StoreProducer().store(config, this.index);
    }

    private static Repository repository(final String name, final Optional<Long> quota) {
        return new Repository(name, Format.MAVEN, URI.create("https://" + name + ".example.org/"), List.of(), quota);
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
        return new Resource(new ResourceKey(repository, "https://upstream.example", path), false,
                Verification.UNVERIFIED);
    }
}
