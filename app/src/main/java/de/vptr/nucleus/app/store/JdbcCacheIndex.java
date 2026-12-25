package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.jboss.logging.Logger;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.ResourceKey;

/**
 * The cache index in PostgreSQL. Each method is one statement on an auto-committing connection, which makes it atomic
 * and committed on return; {@link #find} may follow its search with a second one that records the access. The data
 * source must not take part in JTA transactions, or a caller's rollback would undo it.
 */
@Singleton
public final class JdbcCacheIndex implements CacheIndex {

    private static final Logger LOG = Logger.getLogger(JdbcCacheIndex.class);
    private static final int TIMEOUT_SECONDS = 10;
    /** For the statements over all content, which can take long with very many rows. */
    private static final int ALL_CONTENT_TIMEOUT_SECONDS = 120;
    /** How much longer than its limit a statement waits for a silent server; the driver's own cancelling adds to it. */
    private static final int SILENCE_MARGIN_SECONDS = 5;

    private static final String FIND = """
            SELECT sha256, size, verification, content_type, fetched_at,
                accessed_at < now() - interval '1 hour' AS outdated
            FROM cache_entry JOIN blob USING (sha256)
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
            INSERT INTO cache_entry (sha256, repository, upstream, path, verification, content_type, fetched_at)
            VALUES (?, ?, ?, ?, ?, NULLIF(?, ''), ?)
            ON CONFLICT (repository, upstream, path)
            DO UPDATE SET sha256 = EXCLUDED.sha256, verification = EXCLUDED.verification,
                content_type = EXCLUDED.content_type, fetched_at = EXCLUDED.fetched_at,
                accessed_at = EXCLUDED.accessed_at
            RETURNING sha256
            """;

    /** The age is checked again, so that of requests that found the entry outdated only one writes. */
    private static final String TOUCH = """
            UPDATE cache_entry SET accessed_at = now()
            WHERE repository = ? AND upstream = ? AND path = ? AND accessed_at < now() - interval '1 hour'
            RETURNING sha256
            """;

    private static final String FORGET = """
            DELETE FROM cache_entry WHERE repository = ? AND upstream = ? AND path = ? RETURNING sha256
            """;

    /** An empty text stands for all repositories, since none has a blank name. */
    private static final String CONTENTS = """
            SELECT sha256, size FROM cache_entry JOIN blob USING (sha256) WHERE ? IN ('', repository)
            GROUP BY sha256, size ORDER BY max(accessed_at)
            """;

    private static final String DROP = """
            DELETE FROM cache_entry WHERE sha256 = ANY (?) AND ? IN ('', repository) RETURNING sha256
            """;

    private static final String COLLECT = """
            DELETE FROM blob WHERE NOT EXISTS (SELECT FROM cache_entry WHERE cache_entry.sha256 = blob.sha256)
            RETURNING sha256
            """;

    /** A query has to return rows: this one does if it wrote the row. */
    private static final String RECORD_OPENING = """
            INSERT INTO store_opening DEFAULT VALUES ON CONFLICT DO NOTHING RETURNING only_row
            """;

    private static final String IS_BLANK = """
            SELECT NOT EXISTS (SELECT FROM store_opening) AS blank
            """;

    private final DataSource dataSource;
    private final int limit;
    private final int allContentLimit;
    private final int silenceMargin;

    /** Uses a data source whose schema is migrated. */
    @Inject
    public JdbcCacheIndex(final DataSource dataSource) {
        this(dataSource, TIMEOUT_SECONDS, ALL_CONTENT_TIMEOUT_SECONDS, SILENCE_MARGIN_SECONDS);
    }

    /** With limits in seconds that a test can wait for. */
    JdbcCacheIndex(final DataSource dataSource, final int limit, final int allContentLimit, final int silenceMargin) {
        this.dataSource = dataSource;
        this.limit = limit;
        this.allContentLimit = allContentLimit;
        this.silenceMargin = silenceMargin;
    }

    @Override
    public Optional<CacheEntry> find(final ResourceKey key) throws IOException {
        final var found = this
                .query(this.limit, FIND,
                        row -> new Found(
                                new CacheEntry(sha256(row), row.getLong("size"),
                                        Verification.valueOf(row.getString("verification")),
                                        Optional.ofNullable(row.getString("content_type")),
                                        row.getObject("fetched_at", OffsetDateTime.class).toInstant()),
                                row.getBoolean("outdated")),
                        key.repository(), key.upstream(), key.path())
                .stream().findFirst();
        if (found.filter(Found::outdated).isPresent()) {
            this.recordAccess(key);
        }
        return found.map(Found::entry);
    }

    @Override
    public Digest claimFirstUse(final ResourceKey key, final Digest sha256) throws IOException {
        return this.query(this.limit, CLAIM, JdbcCacheIndex::sha256, key.repository(), key.path(), key.upstream(),
                sha256.hex()).getFirst();
    }

    @Override
    public void publish(final ResourceKey key, final CacheEntry entry) throws IOException {
        final var sha256 = entry.sha256().hex();
        this.query(this.limit, PUBLISH, JdbcCacheIndex::sha256, sha256, entry.size(), sha256, key.repository(),
                key.upstream(), key.path(), entry.verification().name(), entry.contentType().orElse(""),
                entry.fetchedAt().atOffset(ZoneOffset.UTC));
    }

    @Override
    public void forget(final ResourceKey key) throws IOException {
        this.query(this.limit, FORGET, JdbcCacheIndex::sha256, key.repository(), key.upstream(), key.path());
    }

    @Override
    public SequencedMap<Digest, Long> contents(final Optional<String> repository) throws IOException {
        final var contents = new LinkedHashMap<Digest, Long>();
        this.query(this.allContentLimit, CONTENTS, row -> Map.entry(sha256(row), row.getLong("size")),
                repository.orElse("")).forEach(content -> contents.put(content.getKey(), content.getValue()));
        return contents;
    }

    @Override
    public void drop(final Optional<String> repository, final Set<Digest> contents) throws IOException {
        this.query(this.allContentLimit, DROP, JdbcCacheIndex::sha256,
                contents.stream().map(Digest::hex).toArray(String[]::new), repository.orElse(""));
    }

    @Override
    public Set<Digest> collect() throws IOException {
        return Set.copyOf(this.query(this.allContentLimit, COLLECT, JdbcCacheIndex::sha256));
    }

    @Override
    public boolean isBlank() throws IOException {
        return this.query(this.limit, IS_BLANK, row -> row.getBoolean("blank")).getFirst();
    }

    @Override
    public void recordOpening() throws IOException {
        this.query(this.limit, RECORD_OPENING, row -> row.getBoolean("only_row"));
    }

    /** The entry is found whether or not this works. */
    private void recordAccess(final ResourceKey key) {
        try {
            this.query(this.limit, TOUCH, JdbcCacheIndex::sha256, key.repository(), key.upstream(), key.path());
        } catch (final IOException e) {
            // Only the SQL state: a database driver's message can name the user.
            final var state = ((SQLException) Objects.requireNonNull(e.getCause())).getSQLState();
            LOG.warn(("The access to a cached resource could not be recorded: SQL state " + state).replaceAll("[\r\n]",
                    "?"));
        }
    }

    private static Digest sha256(final ResultSet row) throws SQLException {
        return new Digest(DigestAlgorithm.SHA256, row.getString("sha256"));
    }

    private <T> List<T> query(final int seconds, final String sql, final RowReader<T> reader,
            final Object... parameters) throws IOException {
        try (var connection = this.dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            // The query timeout needs a server that answers. Set on every call, since the pool sets its own on a
            // returned connection; the driver needs no executor.
            connection.setNetworkTimeout(Runnable::run, (int) TimeUnit.SECONDS.toMillis(seconds + this.silenceMargin));
            statement.setQueryTimeout(seconds);
            for (var i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var rows = statement.executeQuery()) {
                final var found = new ArrayList<T>();
                while (rows.next()) {
                    found.add(reader.read(rows));
                }
                return found;
            }
        } catch (final SQLException e) {
            throw new IOException("The cache index could not be read or written", e);
        }
    }

    /** An entry, and whether its last access is to be recorded anew. */
    private record Found(CacheEntry entry, boolean outdated) {
    }

    /** Reads the current row. */
    @FunctionalInterface
    private interface RowReader<T> {
        T read(ResultSet row) throws SQLException;
    }
}
