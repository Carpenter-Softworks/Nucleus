package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import javax.sql.DataSource;

import jakarta.inject.Inject;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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

    @Inject
    CacheIndex index;

    @Inject
    DataSource dataSource;

    private final String repository = UUID.randomUUID().toString();
    private final ResourceKey key = new ResourceKey(this.repository, "first upstream", "a/b.jar");
    private final ResourceKey sameKeyElsewhere = new ResourceKey(this.repository, "second upstream", "a/b.jar");

    @ParameterizedTest
    @EnumSource(Verification.class)
    void publishedEntryIsFoundUnderItsKeyOnly(final Verification verification) throws Exception {
        assertEquals(Optional.empty(), this.index.find(this.key));
        final var entry = new CacheEntry(randomSha256(), Long.MAX_VALUE, verification);
        this.index.publish(this.key, entry);
        assertEquals(Optional.of(entry), this.index.find(this.key));
        assertEquals(Optional.empty(), this.index.find(this.sameKeyElsewhere));
    }

    @Test
    void publishingAgainReplacesTheEntry() throws Exception {
        final var shared = new CacheEntry(randomSha256(), 0, Verification.UNVERIFIED);
        this.index.publish(this.key, shared);
        this.index.publish(this.sameKeyElsewhere, shared);
        final var replacement = new CacheEntry(randomSha256(), 1, Verification.VERIFIED);
        this.index.publish(this.key, replacement);
        assertEquals(Optional.of(replacement), this.index.find(this.key));
        assertEquals(Optional.of(shared), this.index.find(this.sameKeyElsewhere));
    }

    @Test
    void firstClaimStaysOnRecord() throws Exception {
        final var first = randomSha256();
        assertEquals(first, this.index.claimFirstUse(this.key, first));
        assertEquals(first, this.index.claimFirstUse(this.key, first));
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
        this.index.publish(this.key, new CacheEntry(first, 1, Verification.VERIFIED));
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

    private int update(final String sql, final String value) throws SQLException {
        try (var connection = this.dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, value);
            return statement.executeUpdate();
        }
    }

    private static Digest randomSha256() {
        return new Digest(DigestAlgorithm.SHA256, (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", ""));
    }
}
