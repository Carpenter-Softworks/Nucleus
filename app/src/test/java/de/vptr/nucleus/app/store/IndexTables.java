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
}
