package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import javax.sql.DataSource;

import jakarta.inject.Inject;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.ResourceKey;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;

/** The database outlives each test, so every test uses a repository and digests of its own. */
@QuarkusTest
@Timeout(10)
class JdbcCacheIndexTest {

    /** Enough that some statements overlap, and fewer than the pool holds. */
    private static final int RACERS = 16;

    @Inject
    CacheIndex index;

    @Inject
    DataSource dataSource;

    private final String repository = UUID.randomUUID().toString();
    private final ResourceKey key = new ResourceKey(this.repository, "first upstream", "a/b.jar");
    private final ResourceKey sameKeyElsewhere = new ResourceKey(this.repository, "second upstream", "a/b.jar");
    private final ResourceKey otherPath = new ResourceKey(this.repository, "first upstream", "a/c.jar");

    @ParameterizedTest
    @EnumSource(Verification.class)
    void publishedEntryIsFoundUnderItsKeyOnly(final Verification verification) throws Exception {
        assertEquals(Optional.empty(), this.index.find(this.key));
        final var entry = new CacheEntry(randomSha256(), Long.MAX_VALUE, verification, Optional.empty());
        this.index.publish(this.key, entry);
        assertEquals(Optional.of(entry), this.index.find(this.key));
        assertEquals(Optional.empty(), this.index.find(this.sameKeyElsewhere));
        assertEquals(Optional.empty(), this.index.find(this.otherPath));
        final var other = new CacheEntry(randomSha256(), 1, verification, Optional.empty());
        this.index.publish(this.otherPath, other);
        assertEquals(Optional.of(entry), this.index.find(this.key));
        assertEquals(Optional.of(other), this.index.find(this.otherPath));
    }

    @Test
    void publishingAgainReplacesTheEntry() throws Exception {
        final var shared = new CacheEntry(randomSha256(), 0, Verification.UNVERIFIED, Optional.empty());
        this.index.publish(this.key, shared);
        this.index.publish(this.sameKeyElsewhere, shared);
        final var replacement = new CacheEntry(randomSha256(), 1, Verification.VERIFIED, Optional.empty());
        this.index.publish(this.key, replacement);
        assertEquals(Optional.of(replacement), this.index.find(this.key));
        assertEquals(Optional.of(shared), this.index.find(this.sameKeyElsewhere));
    }

    @Test
    void contentTypeIsKeptPerEntry() throws Exception {
        final var sha256 = randomSha256();
        final var jar = entryOfType(sha256, Optional.of("application/java-archive"));
        final var zip = entryOfType(sha256, Optional.of("application/zip"));
        this.index.publish(this.key, jar);
        this.index.publish(this.otherPath, zip);
        assertEquals(Optional.of(jar), this.index.find(this.key));
        assertEquals(Optional.of(zip), this.index.find(this.otherPath));
    }

    @Test
    void publishingAgainReplacesTheContentType() throws Exception {
        final var sha256 = randomSha256();
        for (final var type : List.of(Optional.of("text/plain"), Optional.of("text/xml"), Optional.<String>empty())) {
            final var entry = entryOfType(sha256, type);
            this.index.publish(this.key, entry);
            assertEquals(Optional.of(entry), this.index.find(this.key));
        }
    }

    /** The row as it was left by the first migration, before there was a content type. */
    @Test
    void entryWithoutContentTypeIsFound() throws Exception {
        final var entry = entryOfType(randomSha256(), Optional.empty());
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
        final var hex = randomSha256().hex();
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
            final var entry = entryOfType(randomSha256(), Optional.of(type));
            this.index.publish(this.key, entry);
            assertEquals(Optional.of(entry), this.index.find(this.key));
        }
    }

    @Test
    void firstClaimStaysOnRecord() throws Exception {
        final var first = randomSha256();
        assertEquals(first, this.index.claimFirstUse(this.key, first));
        assertEquals(first, this.index.claimFirstUse(this.key, first));
        assertEquals(first, this.index.claimFirstUse(this.key, randomSha256()));
        final var other = randomSha256();
        assertEquals(other, this.index.claimFirstUse(this.otherPath, other));
        assertEquals(first, this.index.claimFirstUse(this.key, randomSha256()));
    }

    @RepeatedTest(20)
    void racingClaimsAgreeOnOneDigest() throws Exception {
        final var digests = List.of(randomSha256(), randomSha256());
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
        final var entry = new CacheEntry(randomSha256(), 1, Verification.VERIFIED, Optional.empty());
        final var keys = IntStream.range(0, RACERS)
                .mapToObj(i -> new ResourceKey(this.repository, "first upstream", "racer/" + i)).toList();
        this.publishTogether(keys, Collections.nCopies(RACERS, entry));
        for (final var each : keys) {
            assertEquals(Optional.of(entry), this.index.find(each));
        }
    }

    @RepeatedTest(20)
    void racingPublicationsUnderOneKeyLeaveOneOfThem() throws Exception {
        final var entries =
                Stream.generate(() -> new CacheEntry(randomSha256(), 1, Verification.VERIFIED, Optional.empty()))
                        .limit(RACERS).toList();
        this.publishTogether(Collections.nCopies(RACERS, this.key), entries);
        assertTrue(entries.contains(this.index.find(this.key).orElseThrow()));
    }

    /** Random text, so that PostgreSQL cannot compress the key to fit its index. */
    @Test
    void longestKeyIsIndexed() throws Exception {
        final var longest =
                new ResourceKey(this.repository, randomText(1000), randomText(1000 - this.repository.length()));
        final var entry = new CacheEntry(randomSha256(), 1, Verification.VERIFIED, Optional.empty());
        assertEquals(entry.sha256(), this.index.claimFirstUse(longest, entry.sha256()));
        this.index.publish(longest, entry);
        assertEquals(Optional.of(entry), this.index.find(longest));
    }

    @Test
    void claimOutlivesTheCallersRollback() throws Exception {
        final var first = randomSha256();
        QuarkusTransaction.begin();
        try {
            this.index.claimFirstUse(this.key, first);
        } finally {
            QuarkusTransaction.rollback();
        }
        assertEquals(first, this.index.claimFirstUse(this.key, randomSha256()));
    }

    @Test
    void claimOutlivesEntryAndBlob() throws Exception {
        final var first = randomSha256();
        this.index.claimFirstUse(this.key, first);
        this.index.publish(this.key, new CacheEntry(first, 1, Verification.VERIFIED, Optional.empty()));
        assertEquals(1, this.update("DELETE FROM cache_entry WHERE sha256 = ?", first.hex()));
        assertEquals(1, this.update("DELETE FROM blob WHERE sha256 = ?", first.hex()));
        assertEquals(Optional.empty(), this.index.find(this.key));
        assertEquals(first, this.index.claimFirstUse(this.key, randomSha256()));
    }

    @Test
    void upstreamsShareOneHistoryRow() throws Exception {
        final var first = randomSha256();
        this.index.claimFirstUse(this.key, first);
        assertEquals(first, this.index.claimFirstUse(this.sameKeyElsewhere, randomSha256()));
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
        return new CacheEntry(sha256, 1, Verification.VERIFIED, contentType);
    }

    private int update(final String sql, final String... values) throws SQLException {
        try (var connection = this.dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            for (var i = 0; i < values.length; i++) {
                statement.setString(i + 1, values[i]);
            }
            return statement.executeUpdate();
        }
    }

    private static String randomText(final int length) {
        return ThreadLocalRandom.current().ints(length, '!', '~' + 1)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    private static Digest randomSha256() {
        return new Digest(DigestAlgorithm.SHA256, (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", ""));
    }
}
