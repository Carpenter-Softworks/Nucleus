package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.util.Set;
import java.util.SortedMap;

import javax.sql.DataSource;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.store.ListedDigests;
import de.vptr.nucleus.core.store.ResourceKey;

/**
 * The listed digests in PostgreSQL. Each method is one statement on an auto-committing connection, which makes it
 * atomic and committed on return. The data source must not take part in JTA transactions.
 */
@Singleton
public final class JdbcListedDigests implements ListedDigests {

    private static final int TIMEOUT_SECONDS = 10;
    /** A list can name very many files. */
    private static final int RECORD_TIMEOUT_SECONDS = 60;

    private static final String IS_RECORDED = """
            SELECT path FROM listing WHERE repository = ? AND upstream = ? AND path = ?
            """;

    private static final String FIND = """
            SELECT sha256 FROM listed_digest WHERE repository = ? AND upstream = ? AND path = ?
            """;

    /**
     * The files go in as two arrays, in their order. The list is marked in the same statement, so it is on record only
     * with all its files. A query has to return rows: this one does if it marked the list.
     */
    private static final String RECORD = """
            WITH files AS (
                INSERT INTO listed_digest (repository, upstream, path, sha256)
                SELECT ?, ?, file.path, file.sha256 FROM unnest(?::text[], ?::text[]) AS file (path, sha256)
                ON CONFLICT DO NOTHING
            )
            INSERT INTO listing (repository, upstream, path) VALUES (?, ?, ?)
            ON CONFLICT DO NOTHING RETURNING path
            """;

    private final Statements statements;
    private final int limit;
    private final int recordLimit;

    /** Uses a data source whose schema is migrated. */
    @Inject
    public JdbcListedDigests(final DataSource dataSource) {
        this(dataSource, TIMEOUT_SECONDS, RECORD_TIMEOUT_SECONDS, Statements.SILENCE_MARGIN_SECONDS);
    }

    /** With limits in seconds that a test can wait for. */
    JdbcListedDigests(final DataSource dataSource, final int limit, final int recordLimit, final int silenceMargin) {
        this.statements = new Statements(dataSource, silenceMargin);
        this.limit = limit;
        this.recordLimit = recordLimit;
    }

    @Override
    public boolean isRecorded(final ResourceKey list) throws IOException {
        return !this.statements.query(this.limit, connection -> connection.prepareStatement(IS_RECORDED),
                row -> row.getString("path"), list.repository(), list.upstream(), list.path()).isEmpty();
    }

    @Override
    public Set<Digest> find(final ResourceKey file) throws IOException {
        return Set.copyOf(this.statements.query(this.limit, connection -> connection.prepareStatement(FIND),
                Statements::sha256, file.repository(), file.upstream(), file.path()));
    }

    @Override
    public void record(final ResourceKey list, final SortedMap<String, Digest> files) throws IOException {
        this.statements.query(this.recordLimit, connection -> connection.prepareStatement(RECORD),
                row -> row.getString("path"), list.repository(), list.upstream(), files.keySet().toArray(String[]::new),
                files.values().stream().map(Digest::hex).toArray(String[]::new), list.repository(), list.upstream(),
                list.path());
    }
}
