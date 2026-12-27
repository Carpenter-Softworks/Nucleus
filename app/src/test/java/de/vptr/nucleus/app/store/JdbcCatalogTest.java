package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;

import javax.sql.DataSource;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import de.vptr.nucleus.app.fill.LogCapture;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.CatalogIndex;
import de.vptr.nucleus.core.store.CatalogIndex.Child;
import de.vptr.nucleus.core.store.CatalogIndex.Children;
import de.vptr.nucleus.core.store.CatalogIndex.Copy;
import de.vptr.nucleus.core.store.CatalogIndex.Entry;
import de.vptr.nucleus.core.store.CatalogIndex.Feed;
import de.vptr.nucleus.core.store.CatalogIndex.Holding;
import de.vptr.nucleus.core.store.ResourceKey;
import io.quarkus.test.junit.QuarkusTest;

/** What a method says about all content needs the entries and blobs to be emptied around each test. */
@QuarkusTest
@Timeout(10)
class JdbcCatalogTest {

    private static final Instant FETCHED = Instant.parse("2026-01-02T03:04:05Z");
    private static final String UPSTREAM = "first upstream";
    private static final String OTHER_UPSTREAM = "second upstream";

    @Inject
    CatalogIndex catalog;

    @Inject
    CacheIndex index;

    @Inject
    DataSource dataSource;

    private final String repository = UUID.randomUUID().toString();

    @BeforeEach
    @AfterEach
    void emptyTables() throws SQLException {
        IndexTables.empty(this.dataSource);
    }

    @Test
    void storedCountsEachContentOnce() throws Exception {
        assertEquals(0, this.catalog.stored());
        final var shared = randomSha256();
        this.publish("a", shared, 5);
        this.publish("b", shared, 5);
        this.publish("c", randomSha256(), 7);
        assertEquals(12, this.catalog.stored());
    }

    @Test
    void holdingsCountPerRepository() throws Exception {
        assertEquals(List.of(), this.catalog.holdings(Map.of()));
        final var shared = randomSha256();
        // "B" comes before "a" by its bytes, which a collation of a language would order the other way.
        this.publish("B", UPSTREAM, "x", shared, 5, FETCHED.plusSeconds(60));
        this.publish("B", UPSTREAM, "y", shared, 5, FETCHED);
        this.publish("B", OTHER_UPSTREAM, "x", randomSha256(), 7, FETCHED);
        this.publish("a", UPSTREAM, "x", shared, 5, FETCHED);
        this.publish("c", UPSTREAM, "x", shared, 5, FETCHED);
        this.publish("c", OTHER_UPSTREAM, "x", shared, 5, FETCHED.plusSeconds(1));
        assertEquals(
                List.of(new Holding("B", 3, 12, FETCHED.plusSeconds(60), 1), new Holding("a", 1, 5, FETCHED, 0),
                        new Holding("c", 2, 5, FETCHED.plusSeconds(1), 2)),
                this.catalog.holdings(Map.of("B", UPSTREAM, "a", UPSTREAM, "a repository without entries", UPSTREAM)));
        assertEquals(List.of(3L, 1L, 2L),
                this.catalog.holdings(Map.of()).stream().map(Holding::earlierEntries).toList());
    }

    @Test
    void childrenAreFilesAndDirectories() throws Exception {
        final var shared = randomSha256();
        final var jar = randomSha256();
        this.publish("g/a/1/a.jar", jar, 5);
        this.publish("g/a/1/a.pom", shared, 7);
        this.publish("g/a/2/a.jar", shared, 7);
        this.publish("g/a/2/b/c", shared, 7);
        this.publish(this.repository, UPSTREAM, "g/a/maven-metadata.xml", randomSha256(), 3, FETCHED.plusSeconds(60));
        this.publish("top", shared, 7);
        final var root = this.children("", Optional.empty(), 10);
        assertEquals(List.of("g/", "top"), names(root));
        final var directory = root.children().getFirst();
        // The shared content counts once: 5 + 7 + 3.
        assertEquals(new Child("g/", 5, 15, FETCHED.plusSeconds(60), Optional.empty()), directory);
        final var deep = this.children("g/a/", Optional.empty(), 10);
        assertEquals(List.of("1/", "2/", "maven-metadata.xml"), names(deep));
        assertEquals(new Child("1/", 2, 12, FETCHED, Optional.empty()), deep.children().getFirst());
        assertEquals(new Child("2/", 2, 7, FETCHED, Optional.empty()), deep.children().get(1));
        assertFalse(deep.more());
        assertEquals(List.of("a.jar", "a.pom"), names(this.children("g/a/1/", Optional.empty(), 10)));
        assertEquals(new Children(List.of(), false), this.children("h/", Optional.empty(), 10));
    }

    @Test
    void fileHasItsEntry() throws Exception {
        final var sha256 = randomSha256();
        this.index.publish(new ResourceKey(this.repository, UPSTREAM, "with"),
                new CacheEntry(sha256, 5, Verification.CORRUPTION_CHECKED, Optional.of("text/plain"), FETCHED));
        this.index.publish(new ResourceKey(this.repository, UPSTREAM, "without"),
                new CacheEntry(sha256, 5, Verification.VERIFIED, Optional.empty(), FETCHED));
        this.update("UPDATE cache_entry SET accessed_at = ?::timestamptz", FETCHED.atOffset(ZoneOffset.UTC).toString());
        assertEquals(
                List.of(new Child("with", 1, 5, FETCHED,
                        Optional.of(new Entry(sha256, Verification.CORRUPTION_CHECKED, Optional.of("text/plain"),
                                FETCHED))),
                        new Child("without", 1, 5, FETCHED,
                                Optional.of(new Entry(sha256, Verification.VERIFIED, Optional.empty(), FETCHED)))),
                this.children("", Optional.empty(), 10).children());
    }

    /** By the UTF-8 bytes: U+FFFD comes before U+10000, which the order of UTF-16 units would turn around. */
    @Test
    void namesAreOrderedByTheirBytesAndPagedByThem() throws Exception {
        final var ordered = List.of("Z", "a", "a-b", "a.jar", "a/", "z", Character.toString(0xE9),
                Character.toString(0xFFFD), Character.toString(0x10000));
        for (final var name : ordered.reversed()) {
            this.publish(name.endsWith("/") ? name + "file" : name, randomSha256(), 1);
        }
        final var all = this.children("", Optional.empty(), ordered.size());
        assertEquals(ordered, names(all));
        assertFalse(all.more());
        assertEquals(ordered, names(this.children("", Optional.empty(), Integer.MAX_VALUE)));
        for (var limit = 1; limit <= ordered.size(); limit++) {
            final var paged = new ArrayList<String>();
            var after = Optional.<String>empty();
            var more = true;
            while (more) {
                final var page = this.children("", after, limit);
                assertEquals(Math.min(limit, ordered.size() - paged.size()), page.children().size());
                paged.addAll(names(page));
                after = Optional.of(paged.getLast());
                more = page.more();
                assertEquals(paged.size() < ordered.size(), more);
            }
            assertEquals(ordered, paged);
        }
    }

    @Test
    void prefixIsMatchedLiterally() throws Exception {
        this.publish("a%_/x", randomSha256(), 1);
        this.publish("abc/y", randomSha256(), 1);
        this.publish("a%b/z", randomSha256(), 1);
        assertEquals(List.of("x"), names(this.children("a%_/", Optional.empty(), 10)));
    }

    @Test
    void pathThatIsThePrefixIsNoChild() throws Exception {
        this.publish("a/", randomSha256(), 1);
        this.publish("a/b", randomSha256(), 1);
        assertEquals(List.of("b"), names(this.children("a/", Optional.empty(), 10)));
        assertEquals(List.of("a/"), names(this.children("", Optional.empty(), 10)));
    }

    @Test
    void childrenKeepToRepositoryAndUpstream() throws Exception {
        this.publish("mine", randomSha256(), 1);
        this.publish(this.repository, OTHER_UPSTREAM, "other identity", randomSha256(), 1, FETCHED);
        this.publish("another repository", UPSTREAM, "other repository", randomSha256(), 1, FETCHED);
        assertEquals(List.of("mine"), names(this.children("", Optional.empty(), 10)));
    }

    @Test
    void newestFeedsNameEachFeedOnce() throws Exception {
        final var newest = randomSha256();
        final var tied = randomSha256();
        final var lone = randomSha256();
        // The newest copy is the one fetched last, whatever date it has.
        this.publishFeed("nvdcve-2.0-modified.json.gz/2026-01-01T00:00:00Z", newest, FETCHED.plusSeconds(60));
        this.publishFeed("nvdcve-2.0-modified.json.gz/2026-02-01T00:00:00Z", randomSha256(), FETCHED);
        this.publishFeed("nvdcve-2.0-modified.meta", randomSha256(), FETCHED.plusSeconds(5));
        this.publishFeed("nvdcve-2.0-2024.json.gz/2026-01-02T00:00:00Z", tied, FETCHED);
        this.publishFeed("nvdcve-2.0-2024.json.gz/2026-01-01T00:00:00Z", randomSha256(), FETCHED);
        this.publishFeed("nvdcve-2.0-2023.meta", randomSha256(), FETCHED);
        this.publishFeed("nvdcve-2.0-2025.json.gz/2026-01-01T00:00:00Z", lone, FETCHED);
        // No NVD file, or not where one is cached.
        for (final var path : List.of("cache.properties", "nvdcve-2.0-2020.json.gz", "nvdcve-2.0-2021.meta/x",
                "nvdcve-2.0-2022.json.gz/", "nvdcve-2.0-2022.json.gz/a/b", "nvdcve-2.0-recent.meta",
                "other/nvdcve-2.0-2019.meta")) {
            this.publishFeed(path, randomSha256(), FETCHED.plusSeconds(600));
        }
        this.publish(this.repository, OTHER_UPSTREAM, "nvdcve-2.0-2018.meta", randomSha256(), 1, FETCHED);
        this.publish("another repository", UPSTREAM, "nvdcve-2.0-2017.meta", randomSha256(), 1, FETCHED);
        assertEquals(List.of(
                new Feed("nvdcve-2.0-2023.json.gz", "nvdcve-2.0-2023.meta", Optional.empty(), Optional.of(FETCHED)),
                new Feed("nvdcve-2.0-2024.json.gz", "nvdcve-2.0-2024.meta",
                        Optional.of(new Copy("2026-01-02T00:00:00Z", FETCHED, tied)), Optional.empty()),
                new Feed("nvdcve-2.0-2025.json.gz", "nvdcve-2.0-2025.meta",
                        Optional.of(new Copy("2026-01-01T00:00:00Z", FETCHED, lone)), Optional.empty()),
                new Feed("nvdcve-2.0-modified.json.gz", "nvdcve-2.0-modified.meta",
                        Optional.of(new Copy("2026-01-01T00:00:00Z", FETCHED.plusSeconds(60), newest)),
                        Optional.of(FETCHED.plusSeconds(5)))),
                this.catalog.newestFeeds(this.repository, UPSTREAM));
    }

    @Test
    void readsLeaveTheTimeOfLastUse() throws Exception {
        this.publishFeed("nvdcve-2.0-2024.meta", randomSha256(), FETCHED);
        this.update("UPDATE cache_entry SET accessed_at = now() - ?::interval", "2 hours");
        final var before = this.accessedAt();
        this.catalog.stored();
        this.catalog.holdings(Map.of(this.repository, UPSTREAM));
        this.children("", Optional.empty(), 10);
        this.catalog.newestFeeds(this.repository, UPSTREAM);
        assertEquals(before, this.accessedAt());
    }

    @Test
    void thirdReadAtOnceFails() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                var locking = this.dataSource.getConnection();
                var statement = locking.createStatement()) {
            locking.setAutoCommit(false);
            statement.execute("LOCK TABLE blob, cache_entry IN ACCESS EXCLUSIVE MODE");
            final var running = List.of(executor.submit(this.catalog::stored),
                    executor.submit(() -> this.catalog.holdings(Map.of())));
            this.awaitWaitingStatements(2);
            final var refused = assertThrows(IOException.class, () -> this.children("", Optional.empty(), 1));
            assertEquals("Too many reads of the cache index at once", refused.getMessage());
            assertFalse(running.getFirst().isDone() || running.getLast().isDone());
            locking.rollback();
            for (final var read : running) {
                read.get();
            }
        }
        // Both places are free again, and a refused read took none.
        for (var i = 0; i < 3; i++) {
            assertEquals(0, this.catalog.stored());
        }
    }

    /** Also gives its place back, or the third attempt would be refused. */
    @Test
    void readPastItsLimitFailsAndLogsTheStateOnly() throws Exception {
        final var limited = new JdbcCatalog(this.dataSource, 1);
        try (var locking = this.dataSource.getConnection(); var statement = locking.createStatement()) {
            locking.setAutoCommit(false);
            statement.execute("LOCK TABLE blob IN ACCESS EXCLUSIVE MODE");
            for (var i = 0; i < 3; i++) {
                try (var log = new LogCapture()) {
                    final var failure = assertThrows(IOException.class, limited::stored);
                    assertEquals("The cache index could not be read or written", failure.getMessage());
                    // query_canceled
                    assertEquals("57014", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
                    assertEquals(List.of("WARN The cache index could not be read for showing it: SQL state 57014"),
                            log.entries());
                }
            }
            locking.rollback();
        }
        assertEquals(0, limited.stored());
    }

    /** Returns once this many statements wait for a lock on the tables. */
    private void awaitWaitingStatements(final int count) throws SQLException, InterruptedException {
        try (var connection = this.dataSource.getConnection();
                var statement = connection.prepareStatement("SELECT count(*) FROM pg_locks WHERE NOT granted "
                        + "AND relation IN ('blob'::regclass, 'cache_entry'::regclass)")) {
            var waiting = 0;
            while (waiting < count) {
                Thread.sleep(10);
                try (var rows = statement.executeQuery()) {
                    waiting = rows.next() ? rows.getInt(1) : 0;
                }
            }
        }
    }

    private Children children(final String prefix, final Optional<String> after, final int limit) throws IOException {
        return this.catalog.children(this.repository, UPSTREAM, prefix, after, limit);
    }

    private void publish(final String path, final Digest sha256, final long size) throws IOException {
        this.publish(this.repository, UPSTREAM, path, sha256, size, FETCHED);
    }

    private void publish(final String in, final String upstream, final String path, final Digest sha256,
            final long size, final Instant fetchedAt) throws IOException {
        this.index.publish(new ResourceKey(in, upstream, path),
                new CacheEntry(sha256, size, Verification.VERIFIED, Optional.empty(), fetchedAt));
    }

    private void publishFeed(final String path, final Digest sha256, final Instant fetchedAt) throws IOException {
        this.publish(this.repository, UPSTREAM, path, sha256, 1, fetchedAt);
    }

    private void update(final String sql, final String value) throws SQLException {
        try (var connection = this.dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, value);
            assertTrue(statement.executeUpdate() > 0);
        }
    }

    private Instant accessedAt() throws SQLException {
        try (var connection = this.dataSource.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT accessed_at FROM cache_entry")) {
            return rows.next() ? rows.getTimestamp(1).toInstant() : fail("no entry");
        }
    }

    private static List<String> names(final Children level) {
        return level.children().stream().map(Child::name).toList();
    }

    private static Digest randomSha256() {
        return new Digest(DigestAlgorithm.SHA256, (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", ""));
    }
}
