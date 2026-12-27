package de.vptr.nucleus.app.store;

import java.sql.SQLException;

import javax.sql.DataSource;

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
