package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

import javax.sql.DataSource;

import jakarta.inject.Singleton;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.ResourceKey;

/**
 * The cache index in PostgreSQL. Each method is one statement on an auto-committing connection, which makes it atomic
 * and committed on return. The data source must not take part in JTA transactions, or a caller's rollback would undo
 * it.
 */
@Singleton
public final class JdbcCacheIndex implements CacheIndex {

    private static final int TIMEOUT_SECONDS = 10;

    private static final String FIND = """
            SELECT sha256, size, verification, content_type FROM cache_entry JOIN blob USING (sha256)
            WHERE repository = ? AND upstream = ? AND path = ?
            """;

    /** The update changes nothing: it makes the statement return the row on record, which DO NOTHING would not. */
    private static final String CLAIM = """
            INSERT INTO first_use (repository, path, upstream, sha256) VALUES (?, ?, ?, ?)
            ON CONFLICT (repository, path) DO UPDATE SET sha256 = first_use.sha256
            RETURNING sha256
            """;

    /**
     * PostgreSQL checks the foreign key at the end of the statement, when both rows are there. A missing content type
     * is passed as an empty text, because the parameters of a query hold no null.
     */
    private static final String PUBLISH = """
            WITH stored AS (INSERT INTO blob (sha256, size) VALUES (?, ?) ON CONFLICT DO NOTHING)
            INSERT INTO cache_entry (sha256, repository, upstream, path, verification, content_type)
            VALUES (?, ?, ?, ?, ?, NULLIF(?, ''))
            ON CONFLICT (repository, upstream, path)
            DO UPDATE SET sha256 = EXCLUDED.sha256, verification = EXCLUDED.verification,
                content_type = EXCLUDED.content_type
            RETURNING sha256
            """;

    private final DataSource dataSource;

    /** Uses a data source whose schema is migrated. */
    public JdbcCacheIndex(final DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Optional<CacheEntry> find(final ResourceKey key) throws IOException {
        return this.query(FIND,
                row -> new CacheEntry(sha256(row), row.getLong("size"),
                        Verification.valueOf(row.getString("verification")),
                        Optional.ofNullable(row.getString("content_type"))),
                key.repository(), key.upstream(), key.path());
    }

    @Override
    public Digest claimFirstUse(final ResourceKey key, final Digest sha256) throws IOException {
        return this.query(CLAIM, JdbcCacheIndex::sha256, key.repository(), key.path(), key.upstream(), sha256.hex())
                .orElseThrow();
    }

    @Override
    public void publish(final ResourceKey key, final CacheEntry entry) throws IOException {
        final var sha256 = entry.sha256().hex();
        this.query(PUBLISH, JdbcCacheIndex::sha256, sha256, entry.size(), sha256, key.repository(), key.upstream(),
                key.path(), entry.verification().name(), entry.contentType().orElse(""));
    }

    private static Digest sha256(final ResultSet row) throws SQLException {
        return new Digest(DigestAlgorithm.SHA256, row.getString("sha256"));
    }

    private <T> Optional<T> query(final String sql, final RowReader<T> reader, final Object... parameters)
            throws IOException {
        try (var connection = this.dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(TIMEOUT_SECONDS);
            for (var i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(reader.read(rows)) : Optional.empty();
            }
        } catch (final SQLException e) {
            throw new IOException("The cache index could not be read or written", e);
        }
    }

    /** Reads the current row. */
    @FunctionalInterface
    private interface RowReader<T> {
        T read(ResultSet row) throws SQLException;
    }
}
