package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import javax.sql.DataSource;

import jakarta.inject.Inject;

import org.eclipse.microprofile.config.ConfigProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import de.vptr.nucleus.app.fill.LogCapture;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.ListedDigests;
import de.vptr.nucleus.core.store.ResourceKey;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.agroal.api.security.NamePrincipal;
import io.agroal.api.security.SimplePassword;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;

/**
 * The database outlives each test, so every test uses a repository and digests of its own. What a method says about all
 * content needs the entries and blobs to be emptied too.
 */
@QuarkusTest
@Timeout(10)
@SuppressWarnings("PMD.TooManyMethods") // One or more tests for each promise of the index, and their helpers.
class JdbcCacheIndexTest {

    /** Enough that some statements overlap, and fewer than the pool holds. */
    private static final int RACERS = 16;
    private static final Instant FETCHED = Instant.parse("2026-01-02T03:04:05Z");

    @Inject
    CacheIndex index;

    @Inject
    DataSource dataSource;

    private final String repository = UUID.randomUUID().toString();
    private final ResourceKey key = new ResourceKey(this.repository, "first upstream", "a/b.jar");
    private final ResourceKey sameKeyElsewhere = new ResourceKey(this.repository, "second upstream", "a/b.jar");
    private final ResourceKey otherPath = new ResourceKey(this.repository, "first upstream", "a/c.jar");

    @BeforeEach
    @AfterEach
    void emptyTables() throws SQLException {
        IndexTables.empty(this.dataSource);
    }

    @ParameterizedTest
    @EnumSource(Verification.class)
    void publishedEntryIsFoundUnderItsKeyOnly(final Verification verification) throws Exception {
        assertEquals(Optional.empty(), this.index.find(this.key));
        final var entry =
                new CacheEntry(IndexTables.randomSha256(), Long.MAX_VALUE, verification, Optional.empty(), FETCHED);
        this.index.publish(this.key, entry);
        assertEquals(Optional.of(entry), this.index.find(this.key));
        assertEquals(Optional.empty(), this.index.find(this.sameKeyElsewhere));
        assertEquals(Optional.empty(), this.index.find(this.otherPath));
        final var other = new CacheEntry(IndexTables.randomSha256(), 1, verification, Optional.empty(), FETCHED);
        this.index.publish(this.otherPath, other);
        assertEquals(Optional.of(entry), this.index.find(this.key));
        assertEquals(Optional.of(other), this.index.find(this.otherPath));
    }

    @Test
    void publishingAgainReplacesTheEntry() throws Exception {
        final var shared =
                new CacheEntry(IndexTables.randomSha256(), 0, Verification.UNVERIFIED, Optional.empty(), FETCHED);
        this.index.publish(this.key, shared);
        this.index.publish(this.sameKeyElsewhere, shared);
        final var replacement =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        this.index.publish(this.key, replacement);
        assertEquals(Optional.of(replacement), this.index.find(this.key));
        assertEquals(Optional.of(shared), this.index.find(this.sameKeyElsewhere));
    }

    @Test
    void contentTypeIsKeptPerEntry() throws Exception {
        final var sha256 = IndexTables.randomSha256();
        final var jar = entryOfType(sha256, Optional.of("application/java-archive"));
        final var zip = entryOfType(sha256, Optional.of("application/zip"));
        this.index.publish(this.key, jar);
        this.index.publish(this.otherPath, zip);
        assertEquals(Optional.of(jar), this.index.find(this.key));
        assertEquals(Optional.of(zip), this.index.find(this.otherPath));
    }

    @Test
    void publishingAgainReplacesTheContentType() throws Exception {
        final var sha256 = IndexTables.randomSha256();
        for (final var type : List.of(Optional.of("text/plain"), Optional.of("text/xml"), Optional.<String>empty())) {
            final var entry = entryOfType(sha256, type);
            this.index.publish(this.key, entry);
            assertEquals(Optional.of(entry), this.index.find(this.key));
        }
    }

    @Test
    void publishingAgainRenewsTheTime() throws Exception {
        final var sha256 = IndexTables.randomSha256();
        for (final var fetchedAt : List.of(FETCHED, FETCHED.plusSeconds(60))) {
            final var entry = new CacheEntry(sha256, 1, Verification.VERIFIED, Optional.empty(), fetchedAt);
            this.index.publish(this.key, entry);
            assertEquals(Optional.of(entry), this.index.find(this.key));
        }
    }

    @Test
    void forgettingRemovesOneEntryAndNothingElse() throws Exception {
        final var entry = entryOfType(IndexTables.randomSha256(), Optional.empty());
        this.index.claimFirstUse(this.key, entry.sha256());
        this.index.publish(this.key, entry);
        this.index.publish(this.otherPath, entry);
        this.index.forget(this.key);
        assertEquals(Optional.empty(), this.index.find(this.key));
        assertEquals(Optional.of(entry), this.index.find(this.otherPath));
        assertEquals(entry.sha256(), this.index.claimFirstUse(this.key, IndexTables.randomSha256()));
        this.index.forget(this.otherPath);
        // The blob's row stayed, so that its file is found.
        assertEquals(Set.of(entry.sha256()), this.index.collect());
        this.index.forget(this.key);
    }

    /** A row written without the columns that may be null or have a default. */
    @Test
    void entryWithoutContentTypeIsFound() throws Exception {
        final var entry =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), Instant.EPOCH);
        final var hex = entry.sha256().hex();
        assertEquals(1, this.update("INSERT INTO blob (sha256, size) VALUES (?, 1)", hex));
        assertEquals(1, this.update("""
                INSERT INTO cache_entry (sha256, repository, upstream, path, verification)
                VALUES (?, ?, 'first upstream', 'a/b.jar', 'VERIFIED')
                """, hex, this.repository));
        assertEquals(Optional.of(entry), this.index.find(this.key));
    }

    /** The same ones that {@code UpstreamResponse} drops. */
    @ParameterizedTest
    @MethodSource
    void unusableContentTypeIsRefused(final String type) throws Exception {
        final var hex = IndexTables.randomSha256().hex();
        assertEquals(1, this.update("INSERT INTO blob (sha256, size) VALUES (?, 1)", hex));
        final var refused = assertThrows(SQLException.class, () -> this.update("""
                INSERT INTO cache_entry (sha256, repository, upstream, path, verification, content_type)
                VALUES (?, ?, 'first upstream', 'a/b.jar', 'VERIFIED', ?)
                """, hex, this.repository, type));
        // check_violation
        assertEquals("23514", refused.getSQLState());
    }

    static Stream<String> unusableContentTypeIsRefused() {
        return Stream.of("text/plain\r\nSet-Cookie: a=b", "text/plain\n", "", "   ", " text/plain", "a".repeat(256),
                "text/\tplain", "text/pläin", "text/plain" + (char) 0x7F);
    }

    @Test
    void usableContentTypeIsKept() throws Exception {
        for (final var type : List.of("a".repeat(255), "text/plain; charset=utf-8")) {
            final var entry = entryOfType(IndexTables.randomSha256(), Optional.of(type));
            this.index.publish(this.key, entry);
            assertEquals(Optional.of(entry), this.index.find(this.key));
        }
    }

    @Test
    void firstClaimStaysOnRecord() throws Exception {
        final var first = IndexTables.randomSha256();
        assertEquals(first, this.index.claimFirstUse(this.key, first));
        assertEquals(first, this.index.claimFirstUse(this.key, first));
        assertEquals(first, this.index.claimFirstUse(this.key, IndexTables.randomSha256()));
        final var other = IndexTables.randomSha256();
        assertEquals(other, this.index.claimFirstUse(this.otherPath, other));
        assertEquals(first, this.index.claimFirstUse(this.key, IndexTables.randomSha256()));
    }

    @RepeatedTest(20)
    void racingClaimsAgreeOnOneDigest() throws Exception {
        final var digests = List.of(IndexTables.randomSha256(), IndexTables.randomSha256());
        final var start = new CyclicBarrier(digests.size());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var claims = digests.stream().map(digest -> executor.submit(() -> {
                start.await();
                return this.index.claimFirstUse(this.key, digest);
            })).toList();
            final var recorded = claims.getFirst().get();
            assertTrue(digests.contains(recorded));
            assertEquals(recorded, claims.getLast().get());
        }
    }

    @RepeatedTest(20)
    void racingPublicationsOfNewContentAllSucceed() throws Exception {
        final var entry =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        final var keys = IntStream.range(0, RACERS)
                .mapToObj(i -> new ResourceKey(this.repository, "first upstream", "racer/" + i)).toList();
        this.publishTogether(keys, Collections.nCopies(RACERS, entry));
        for (final var each : keys) {
            assertEquals(Optional.of(entry), this.index.find(each));
        }
    }

    @RepeatedTest(20)
    void racingPublicationsUnderOneKeyLeaveOneOfThem() throws Exception {
        final var entries = Stream.generate(
                () -> new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED))
                .limit(RACERS).toList();
        this.publishTogether(Collections.nCopies(RACERS, this.key), entries);
        assertTrue(entries.contains(this.index.find(this.key).orElseThrow()));
    }

    /** Random text, so that PostgreSQL cannot compress the key to fit its index. */
    @Test
    void longestKeyIsIndexed() throws Exception {
        final var longest =
                new ResourceKey(this.repository, randomText(1000), randomText(1000 - this.repository.length()));
        final var entry =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        assertEquals(entry.sha256(), this.index.claimFirstUse(longest, entry.sha256()));
        this.index.publish(longest, entry);
        assertEquals(Optional.of(entry), this.index.find(longest));
    }

    @Test
    void claimOutlivesTheCallersRollback() throws Exception {
        final var first = IndexTables.randomSha256();
        QuarkusTransaction.begin();
        try {
            this.index.claimFirstUse(this.key, first);
        } finally {
            QuarkusTransaction.rollback();
        }
        assertEquals(first, this.index.claimFirstUse(this.key, IndexTables.randomSha256()));
    }

    @Test
    void claimOutlivesEntryAndBlob() throws Exception {
        final var first = IndexTables.randomSha256();
        this.index.claimFirstUse(this.key, first);
        this.index.publish(this.key, new CacheEntry(first, 1, Verification.VERIFIED, Optional.empty(), FETCHED));
        assertEquals(1, this.update("DELETE FROM cache_entry WHERE sha256 = ?", first.hex()));
        assertEquals(1, this.update("DELETE FROM blob WHERE sha256 = ?", first.hex()));
        assertEquals(Optional.empty(), this.index.find(this.key));
        assertEquals(first, this.index.claimFirstUse(this.key, IndexTables.randomSha256()));
    }

    @Test
    void upstreamsShareOneHistoryRow() throws Exception {
        final var first = IndexTables.randomSha256();
        this.index.claimFirstUse(this.key, first);
        assertEquals(first, this.index.claimFirstUse(this.sameKeyElsewhere, IndexTables.randomSha256()));
        assertEquals(1, this.update("DELETE FROM first_use WHERE upstream = 'first upstream' AND repository = ?",
                this.repository));
        assertEquals(0, this.update("DELETE FROM first_use WHERE repository = ?", this.repository));
    }

    @Test
    void unreachableDatabaseIsAnIoFailure() throws Exception {
        final var closedPort = new AgroalDataSourceConfigurationSupplier()
                .connectionPoolConfiguration(pool -> pool.maxSize(1).connectionFactoryConfiguration(
                        connections -> connections.jdbcUrl("jdbc:postgresql://localhost:1/")));
        try (var unreachable = AgroalDataSource.from(closedPort)) {
            final var failure = assertThrows(IOException.class, () -> new JdbcCacheIndex(unreachable).find(this.key));
            assertEquals("The cache index could not be read or written", failure.getMessage());
            final var refused = assertInstanceOf(SQLException.class, failure.getCause());
            assertInstanceOf(ConnectException.class, refused.getCause());
        }
    }

    @Test
    void contentsListWhatWasUnusedForLongestFirst() throws Exception {
        final var oldest =
                new CacheEntry(IndexTables.randomSha256(), 3, Verification.VERIFIED, Optional.empty(), FETCHED);
        final var newest =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        final var middle =
                new CacheEntry(IndexTables.randomSha256(), 2, Verification.VERIFIED, Optional.empty(), FETCHED);
        this.index.publish(this.key, newest);
        this.index.publish(this.sameKeyElsewhere, oldest);
        this.index.publish(this.otherPath, middle);
        this.accessedAgo(this.key, "1 day");
        this.accessedAgo(this.sameKeyElsewhere, "3 days");
        this.accessedAgo(this.otherPath, "2 days");
        final var contents = this.index.contents(Optional.empty());
        assertEquals(List.of(oldest.sha256(), middle.sha256(), newest.sha256()), List.copyOf(contents.keySet()));
        assertEquals(List.of(3L, 2L, 1L), List.copyOf(contents.values()));
        this.index.find(this.sameKeyElsewhere);
        assertEquals(List.of(middle.sha256(), newest.sha256(), oldest.sha256()),
                List.copyOf(this.index.contents(Optional.empty()).keySet()));
        this.accessedAgo(this.otherPath, "4 days");
        this.index.publish(this.otherPath, middle);
        assertEquals(List.of(newest.sha256(), oldest.sha256(), middle.sha256()),
                List.copyOf(this.index.contents(Optional.empty()).keySet()));
    }

    @Test
    void sharedContentIsListedOncePerScope() throws Exception {
        final var shared =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        final var own = new CacheEntry(IndexTables.randomSha256(), 2, Verification.VERIFIED, Optional.empty(), FETCHED);
        final var elsewhere = this.otherRepository();
        this.index.publish(this.key, shared);
        this.index.publish(this.otherPath, own);
        this.index.publish(this.sameKeyElsewhere, shared);
        this.index.publish(elsewhere, shared);
        this.accessedAgo(this.key, "4 days");
        this.accessedAgo(this.otherPath, "2 days");
        this.accessedAgo(this.sameKeyElsewhere, "3 days");
        this.accessedAgo(elsewhere, "1 day");
        final var all = this.index.contents(Optional.empty());
        assertEquals(Map.of(shared.sha256(), 1L, own.sha256(), 2L), all);
        assertEquals(List.of(own.sha256(), shared.sha256()), List.copyOf(all.keySet()));
        assertEquals(List.of(shared.sha256(), own.sha256()),
                List.copyOf(this.index.contents(Optional.of(this.repository)).keySet()));
        assertEquals(Map.of(shared.sha256(), 1L), this.index.contents(Optional.of(elsewhere.repository())));
        assertEquals(Map.of(), this.index.contents(Optional.of("a repository without entries")));
    }

    @Test
    void dropKeepsToItsRepository() throws Exception {
        final var shared =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        final var other =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        final var elsewhere = this.otherRepository();
        this.index.publish(this.key, shared);
        this.index.publish(this.sameKeyElsewhere, shared);
        this.index.publish(this.otherPath, other);
        this.index.publish(elsewhere, shared);
        this.index.drop(Optional.of(this.repository), Set.of());
        assertEquals(Optional.of(shared), this.index.find(this.key));
        this.index.drop(Optional.of(this.repository), Set.of(shared.sha256()));
        assertEquals(Optional.empty(), this.index.find(this.key));
        assertEquals(Optional.empty(), this.index.find(this.sameKeyElsewhere));
        assertEquals(Optional.of(other), this.index.find(this.otherPath));
        assertEquals(Optional.of(shared), this.index.find(elsewhere));
        this.index.drop(Optional.empty(), Set.of(shared.sha256(), other.sha256()));
        assertEquals(Optional.empty(), this.index.find(this.otherPath));
        assertEquals(Optional.empty(), this.index.find(elsewhere));
    }

    @Test
    void collectReturnsOnlyWhatNoEntryRefersTo() throws Exception {
        final var replaced =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        final var shared =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        this.index.publish(this.key, replaced);
        this.index.publish(this.otherPath, shared);
        this.index.publish(this.sameKeyElsewhere, shared);
        assertEquals(Set.of(), this.index.collect());
        this.index.publish(this.key, shared);
        assertEquals(Set.of(replaced.sha256()), this.index.collect());
        assertEquals(Set.of(), this.index.collect());
        assertEquals(Optional.of(shared), this.index.find(this.key));
    }

    @Test
    void embeddedDigestIsKeptUntilAnEntryWithoutOneReplacesIt() throws Exception {
        final var sha256 = IndexTables.randomSha256();
        final var embedding = new CacheEntry(sha256, 1, Verification.VERIFIED, Optional.empty(), FETCHED,
                Optional.of(IndexTables.randomSha256()));
        this.index.publish(this.key, embedding);
        assertEquals(Optional.of(embedding), this.index.find(this.key));
        final var plain = new CacheEntry(sha256, 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        this.index.publish(this.key, plain);
        assertEquals(Optional.of(plain), this.index.find(this.key));
    }

    @Test
    void historySurvivesDropAndCollect() throws Exception {
        final var first = IndexTables.randomSha256();
        this.index.claimFirstUse(this.key, first);
        this.index.publish(this.key, new CacheEntry(first, 1, Verification.VERIFIED, Optional.empty(), FETCHED));
        this.index.drop(Optional.empty(), Set.of(first));
        assertEquals(Set.of(first), this.index.collect());
        assertEquals(first, this.index.claimFirstUse(this.key, IndexTables.randomSha256()));
    }

    /**
     * The shared database records that a store was opened, which nothing takes back, so this one has a schema of its
     * own.
     */
    @Test
    void onlyAnOpenedStoreMakesTheIndexNotBlank() throws Exception {
        final var schema = newSchema();
        this.migrate(schema);
        try (var pool = pool("SET search_path TO " + schema)) {
            final var fresh = new JdbcCacheIndex(pool);
            assertTrue(fresh.isBlank());
            fresh.claimFirstUse(this.key, IndexTables.randomSha256());
            fresh.publish(this.key,
                    new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED));
            assertTrue(fresh.isBlank());
            fresh.recordOpening();
            assertFalse(fresh.isBlank());
            assertEquals(1, this.update("UPDATE " + schema + ".store_opening SET opened_at = '2000-01-01Z'"));
            fresh.recordOpening();
            assertFalse(fresh.isBlank());
            assertEquals(1, this.update(
                    "UPDATE " + schema + ".store_opening SET opened_at = opened_at WHERE opened_at = '2000-01-01Z'"));
        }
    }

    @Test
    void entryFromBeforeTheTimeWasRecordedCountsAsFetchedIn1970() throws Exception {
        final var schema = newSchema();
        Flyway.configure().dataSource(this.dataSource).schemas(schema).target("1").load().migrate();
        final var sha256 = IndexTables.randomSha256();
        assertEquals(1, this.update("INSERT INTO " + schema + ".blob (sha256, size) VALUES (?, 1)", sha256.hex()));
        assertEquals(1,
                this.update(
                        "INSERT INTO " + schema + ".cache_entry (sha256, repository, upstream, path, verification) "
                                + "VALUES (?, ?, 'first upstream', 'a/b.jar', 'VERIFIED')",
                        sha256.hex(), this.repository));
        this.migrate(schema);
        try (var pool = pool("SET search_path TO " + schema)) {
            assertEquals(Optional.of(new CacheEntry(sha256, 1, Verification.VERIFIED, Optional.empty(), Instant.EPOCH)),
                    new JdbcCacheIndex(pool).find(this.key));
        }
    }

    /** As after a crash between a migration and its record in Flyway's history. */
    @Test
    void migrationsCanRunTwice() throws Exception {
        final var schema = newSchema();
        final var flyway = this.migrate(schema);
        final var first = IndexTables.randomSha256();
        final var entry = new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED,
                Optional.of("text/plain"), FETCHED);
        try (var pool = pool("SET search_path TO " + schema)) {
            final var own = new JdbcCacheIndex(pool);
            own.claimFirstUse(this.key, first);
            own.publish(this.key, entry);
            own.recordOpening();
            final var listed = new JdbcListedDigests(pool);
            listed.record(this.key, new TreeSet<>(Set.of(new ListedDigests.Entry("x/1", first))));
            assertTrue(this.update("DELETE FROM " + schema + ".flyway_schema_history WHERE version IS NOT NULL") > 0);
            assertTrue(flyway.migrate().migrationsExecuted > 0);
            assertEquals(first, own.claimFirstUse(this.key, IndexTables.randomSha256()));
            assertEquals(Optional.of(entry), own.find(this.key));
            assertFalse(own.isBlank());
            assertTrue(listed.isRecorded(this.key));
            assertEquals(Set.of(first), listed.find(new ResourceKey(this.repository, "first upstream", "x/1")));
            assertEquals(0, flyway.migrate().migrationsExecuted);
        }
    }

    /** Over very many rows such a statement can take longer than a lookup may. */
    @Test
    void statementsOverAllContentWaitLongerThanLookups() throws Exception {
        final var limited = new JdbcCacheIndex(this.dataSource, 1, 10, 1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                var locking = this.dataSource.getConnection();
                var statement = locking.createStatement()) {
            locking.setAutoCommit(false);
            statement.execute("LOCK TABLE cache_entry IN ACCESS EXCLUSIVE MODE");
            final var overAll =
                    List.of(executor.submit(() -> limited.contents(Optional.empty())), executor.submit(() -> {
                        limited.drop(Optional.empty(), Set.of());
                        return null;
                    }), executor.submit(limited::collect));
            final var failure = assertThrows(IOException.class, () -> limited.find(this.key));
            // query_canceled
            assertEquals("57014", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
            // By now past the short limit and its margin.
            assertThrows(TimeoutException.class, () -> overAll.getFirst().get(1500, TimeUnit.MILLISECONDS));
            assertEquals(List.of(false, false, false), overAll.stream().map(Future::isDone).toList());
            locking.rollback();
            for (final var waiting : overAll) {
                waiting.get();
            }
        }
    }

    /** A stop interrupts the fills, which must not sit out the limit of a statement that waits. */
    @Test
    void interruptEndsWaitingStatement() throws Exception {
        try (var locking = this.dataSource.getConnection(); var statement = locking.createStatement()) {
            locking.setAutoCommit(false);
            statement.execute("LOCK TABLE cache_entry IN ACCESS EXCLUSIVE MODE");
            final var outcome = new CompletableFuture<Optional<CacheEntry>>();
            // Virtual, as a fill's thread: an interrupt does not end a platform thread's read from a socket.
            final var lookup = Thread.startVirtualThread(() -> {
                try {
                    outcome.complete(this.index.find(this.key));
                } catch (final IOException e) {
                    outcome.completeExceptionally(e);
                }
            });
            IndexTables.awaitWaitingStatements(this.dataSource, 1);
            lookup.interrupt();
            assertTrue(lookup.join(Duration.ofSeconds(3)));
            final var failure = assertThrows(ExecutionException.class, outcome::get);
            assertInstanceOf(SQLException.class, assertInstanceOf(IOException.class, failure.getCause()).getCause());
            locking.rollback();
        }
        assertEquals(Optional.empty(), this.index.find(this.key));
    }

    /** The pool looks after idle connections itself, and must not wait for a silent server without a limit either. */
    @Test
    void returnedConnectionKeepsLimitForSilentServer() throws Exception {
        this.index.find(this.key);
        try (var connection = this.dataSource.getConnection()) {
            assertEquals(15_000, connection.getNetworkTimeout());
        }
    }

    /** The connection was used before, and this pool removes every limit from the socket of a returned one. */
    @Test
    void silentServerEndsLookups() throws Exception {
        // The proxy closes before the executor waits for the lookup, which would otherwise hang a failing test.
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                var proxy = new SilencingProxy(databaseUri());
                var pool = pool(proxy.jdbcUrl(), "SELECT 1")) {
            final var behind = new JdbcCacheIndex(pool, 1, 2, 1);
            assertEquals(Optional.empty(), behind.find(this.key));
            proxy.fallSilent();
            final var lookup = executor.submit(() -> behind.find(this.key));
            final var failure = assertThrows(ExecutionException.class, () -> lookup.get(8, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, failure.getCause());
        }
    }

    @Test
    void accessIsRecordedAtMostOncePerHour() throws Exception {
        this.index.publish(this.key,
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED));
        this.accessedAgo(this.key, "59 minutes");
        final var recent = this.accessedAt(this.key);
        this.index.find(this.key);
        assertEquals(recent, this.accessedAt(this.key));
        this.accessedAgo(this.key, "61 minutes");
        final var outdated = this.accessedAt(this.key);
        this.index.find(this.key);
        final var recorded = this.accessedAt(this.key);
        assertTrue(recorded.isAfter(outdated.plus(Duration.ofHours(1))), () -> outdated + " then " + recorded);
        this.index.find(this.key);
        assertEquals(recorded, this.accessedAt(this.key));
    }

    @Test
    void hitIsServedAlthoughItsAccessCannotBeRecorded() throws Exception {
        final var entry =
                new CacheEntry(IndexTables.randomSha256(), 1, Verification.VERIFIED, Optional.empty(), FETCHED);
        this.index.publish(this.key, entry);
        this.accessedAgo(this.key, "2 hours");
        final var outdated = this.accessedAt(this.key);
        try (var readOnly = pool("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY"); var log = new LogCapture()) {
            assertEquals(Optional.of(entry), new JdbcCacheIndex(readOnly).find(this.key));
            // read_only_sql_transaction
            assertEquals(List.of("WARN The access to a cached resource could not be recorded: SQL state 25006"),
                    log.entries());
        }
        assertEquals(outdated, this.accessedAt(this.key));
    }

    private static String newSchema() {
        return "own_" + UUID.randomUUID().toString().replace("-", "");
    }

    private Flyway migrate(final String schema) {
        final var flyway = Flyway.configure().dataSource(this.dataSource).schemas(schema).load();
        flyway.migrate();
        return flyway;
    }

    private static URI databaseUri() {
        // Without "jdbc:".
        return URI
                .create(ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String.class).substring(5));
    }

    private ResourceKey otherRepository() {
        return new ResourceKey(UUID.randomUUID().toString(), "first upstream", "a/b.jar");
    }

    private void accessedAgo(final ResourceKey entry, final String age) throws SQLException {
        assertEquals(1, this.update("""
                UPDATE cache_entry SET accessed_at = now() - ?::interval
                WHERE repository = ? AND upstream = ? AND path = ?
                """, age, entry.repository(), entry.upstream(), entry.path()));
    }

    private Instant accessedAt(final ResourceKey entry) throws SQLException {
        try (var connection = this.dataSource.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT accessed_at FROM cache_entry WHERE repository = ? AND upstream = ? AND path = ?")) {
            statement.setString(1, entry.repository());
            statement.setString(2, entry.upstream());
            statement.setString(3, entry.path());
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getTimestamp(1).toInstant() : fail("no entry under " + entry);
            }
        }
    }

    /** A pool of its own on the test database, whose connections run this statement first. */
    private static AgroalDataSource pool(final String initialSql) throws SQLException {
        return pool(ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String.class), initialSql);
    }

    private static AgroalDataSource pool(final String url, final String initialSql) throws SQLException {
        final var config = ConfigProvider.getConfig();
        return AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier().connectionPoolConfiguration(
                pool -> pool.maxSize(1).connectionFactoryConfiguration(connections -> connections.initialSql(initialSql)
                        .jdbcUrl(url)
                        .principal(new NamePrincipal(config.getValue("quarkus.datasource.username", String.class)))
                        .credential(
                                new SimplePassword(config.getValue("quarkus.datasource.password", String.class))))));
    }

    private void publishTogether(final List<ResourceKey> keys, final List<CacheEntry> entries) throws Exception {
        final var start = new CyclicBarrier(keys.size());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var publications = IntStream.range(0, keys.size()).mapToObj(i -> executor.submit(() -> {
                start.await();
                this.index.publish(keys.get(i), entries.get(i));
                return null;
            })).toList();
            for (final var publication : publications) {
                publication.get();
            }
        }
    }

    private static CacheEntry entryOfType(final Digest sha256, final Optional<String> contentType) {
        return new CacheEntry(sha256, 1, Verification.VERIFIED, contentType, FETCHED);
    }

    private int update(final String sql, final String... values) throws SQLException {
        return IndexTables.update(this.dataSource, sql, values);
    }

    private static String randomText(final int length) {
        // Without slashes: a resource key refuses the empty and dot segments that they could make.
        return ThreadLocalRandom.current().ints('!', '~' + 1).filter(character -> character != '/').limit(length)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    /** Forwards between its clients and a server until it falls silent: then connections stay open and unanswered. */
    private static final class SilencingProxy implements AutoCloseable {

        private final ServerSocket listening = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private final String database;
        private volatile boolean silent;

        SilencingProxy(final URI server) throws IOException {
            this.database = server.getPath();
            final var _ = this.executor.submit(() -> {
                while (true) {
                    final var client = this.listening.accept();
                    final var upstream = new Socket(server.getHost(), server.getPort());
                    this.sockets.addAll(List.of(client, upstream));
                    final var _ = this.executor.submit(() -> this.forward(client, upstream));
                    final var _ = this.executor.submit(() -> this.forward(upstream, client));
                }
            });
        }

        /** The driver's request to cancel a statement gets no answer either, and the statement waits for that one. */
        String jdbcUrl() {
            return "jdbc:postgresql://" + this.listening.getInetAddress().getHostAddress() + ":"
                    + this.listening.getLocalPort() + this.database + "?cancelSignalTimeout=1";
        }

        void fallSilent() {
            this.silent = true;
        }

        @Override
        public void close() throws IOException {
            this.listening.close();
            for (final var socket : this.sockets) {
                socket.close();
            }
            this.executor.close();
        }

        private Void forward(final Socket from, final Socket to) throws IOException {
            final var buffer = new byte[8192];
            for (var read = from.getInputStream().read(buffer); read >= 0; read = from.getInputStream().read(buffer)) {
                if (!this.silent) {
                    to.getOutputStream().write(buffer, 0, read);
                }
            }
            return null;
        }
    }
}
