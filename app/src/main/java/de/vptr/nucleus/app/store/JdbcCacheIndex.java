package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;

import javax.sql.DataSource;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.jboss.logging.Logger;

import de.vptr.nucleus.core.digest.Digest;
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

    private static final String FIND = """
            SELECT sha256, size, verification, content_type, fetched_at, embedded_sha256,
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
     * or embedded digest is passed as an empty text, because the parameters of a query hold no null.
     */
    private static final String PUBLISH = """
            WITH stored AS (INSERT INTO blob (sha256, size) VALUES (?, ?) ON CONFLICT DO NOTHING)
            INSERT INTO cache_entry
                (sha256, repository, upstream, path, verification, content_type, fetched_at, embedded_sha256)
            VALUES (?, ?, ?, ?, ?, NULLIF(?, ''), ?, NULLIF(?, ''))
            ON CONFLICT (repository, upstream, path)
            DO UPDATE SET sha256 = EXCLUDED.sha256, verification = EXCLUDED.verification,
                content_type = EXCLUDED.content_type, fetched_at = EXCLUDED.fetched_at,
                accessed_at = EXCLUDED.accessed_at, embedded_sha256 = EXCLUDED.embedded_sha256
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

    private final Statements statements;
    private final int limit;
    private final int allContentLimit;

    /** Uses a data source whose schema is migrated. */
    @Inject
    public JdbcCacheIndex(final DataSource dataSource) {
        this(dataSource, TIMEOUT_SECONDS, ALL_CONTENT_TIMEOUT_SECONDS, Statements.SILENCE_MARGIN_SECONDS);
    }

    /** With limits in seconds that a test can wait for. */
    JdbcCacheIndex(final DataSource dataSource, final int limit, final int allContentLimit, final int silenceMargin) {
        this.statements = new Statements(dataSource, silenceMargin);
        this.limit = limit;
        this.allContentLimit = allContentLimit;
    }

    @Override
    public Optional<CacheEntry> find(final ResourceKey key) throws IOException {
        final var found = this.statements.query(this.limit, connection -> connection.prepareStatement(FIND),
                row -> new Found(new CacheEntry(Statements.sha256(row), row.getLong("size"),
                        Verification.valueOf(row.getString("verification")),
                        Optional.ofNullable(row.getString("content_type")), Statements.instant(row, "fetched_at"),
                        Statements.optionalSha256(row, "embedded_sha256")), row.getBoolean("outdated")),
                key.repository(), key.upstream(), key.path()).stream().findFirst();
        if (found.filter(Found::outdated).isPresent()) {
            this.recordAccess(key);
        }
        return found.map(Found::entry);
    }

    @Override
    public Digest claimFirstUse(final ResourceKey key, final Digest sha256) throws IOException {
        return this.statements.query(this.limit, connection -> connection.prepareStatement(CLAIM), Statements::sha256,
                key.repository(), key.path(), key.upstream(), sha256.hex()).getFirst();
    }

    @Override
    public void publish(final ResourceKey key, final CacheEntry entry) throws IOException {
        final var sha256 = entry.sha256().hex();
        this.statements.query(this.limit, connection -> connection.prepareStatement(PUBLISH), Statements::sha256,
                sha256, entry.size(), sha256, key.repository(), key.upstream(), key.path(), entry.verification().name(),
                entry.contentType().orElse(""), entry.fetchedAt().atOffset(ZoneOffset.UTC),
                entry.embedded().map(Digest::hex).orElse(""));
    }

    @Override
    public void forget(final ResourceKey key) throws IOException {
        this.statements.query(this.limit, connection -> connection.prepareStatement(FORGET), Statements::sha256,
                key.repository(), key.upstream(), key.path());
    }

    @Override
    public SequencedMap<Digest, Long> contents(final Optional<String> repository) throws IOException {
        final var contents = new LinkedHashMap<Digest, Long>();
        this.statements
                .query(this.allContentLimit, connection -> connection.prepareStatement(CONTENTS),
                        row -> Map.entry(Statements.sha256(row), row.getLong("size")), repository.orElse(""))
                .forEach(content -> contents.put(content.getKey(), content.getValue()));
        return contents;
    }

    @Override
    public void drop(final Optional<String> repository, final Set<Digest> contents) throws IOException {
        this.statements.query(this.allContentLimit, connection -> connection.prepareStatement(DROP), Statements::sha256,
                contents.stream().map(Digest::hex).toArray(String[]::new), repository.orElse(""));
    }

    @Override
    public Set<Digest> collect() throws IOException {
        return Set.copyOf(this.statements.query(this.allContentLimit,
                connection -> connection.prepareStatement(COLLECT), Statements::sha256));
    }

    @Override
    public boolean isBlank() throws IOException {
        return this.statements
                .query(this.limit, connection -> connection.prepareStatement(IS_BLANK), row -> row.getBoolean("blank"))
                .getFirst();
    }

    @Override
    public void recordOpening() throws IOException {
        this.statements.query(this.limit, connection -> connection.prepareStatement(RECORD_OPENING),
                row -> row.getBoolean("only_row"));
    }

    /** The entry is found whether or not this works. */
    private void recordAccess(final ResourceKey key) {
        try {
            this.statements.query(this.limit, connection -> connection.prepareStatement(TOUCH), Statements::sha256,
                    key.repository(), key.upstream(), key.path());
        } catch (final IOException e) {
            LOG.warn(("The access to a cached resource could not be recorded: SQL state " + Statements.sqlState(e))
                    .replaceAll("[\r\n]", "?"));
        }
    }

    /** An entry, and whether its last access is to be recorded anew. */
    private record Found(CacheEntry entry, boolean outdated) {
    }
}
