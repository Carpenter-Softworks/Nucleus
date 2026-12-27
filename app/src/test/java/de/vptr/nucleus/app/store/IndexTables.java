package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.fail;

import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

import javax.sql.DataSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/** The tables of the shared test database that say what is cached. */
public final class IndexTables {

    private IndexTables() {
    }

    /** Removes all entries and blobs, in one transaction. The history of first uses stays, always. */
    public static void empty(final DataSource dataSource) throws SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DELETE FROM cache_entry; DELETE FROM blob");
        }
    }

    /** Runs one statement with these texts as its parameters, and returns how many rows it changed. */
    public static int update(final DataSource dataSource, final String sql, final String... values)
            throws SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            for (var i = 0; i < values.length; i++) {
                statement.setString(i + 1, values[i]);
            }
            return statement.executeUpdate();
        }
    }

    /** When an entry was last used, of all entries. There must be one. */
    public static Instant lastUse(final DataSource dataSource) throws SQLException {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT max(accessed_at) FROM cache_entry")) {
            return rows.next() ? rows.getTimestamp(1).toInstant() : fail("no row");
        }
    }

    /** The digest of a content that no other test has. */
    static Digest randomSha256() {
        return new Digest(DigestAlgorithm.SHA256, (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", ""));
    }

    /** Returns once this many statements wait for a lock on the tables. */
    public static void awaitWaitingStatements(final DataSource dataSource, final int count)
            throws SQLException, InterruptedException {
        try (var connection = dataSource.getConnection();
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
}
