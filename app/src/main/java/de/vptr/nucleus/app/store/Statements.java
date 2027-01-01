package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/** Runs statements on the cache index, each on a connection of its own and with limits on how long it may take. */
final class Statements {

    /** How much longer than its limit a statement waits for a silent server; the driver's own cancelling adds to it. */
    static final int SILENCE_MARGIN_SECONDS = 5;

    private final DataSource dataSource;
    private final int silenceMargin;

    Statements(final DataSource dataSource, final int silenceMargin) {
        this.dataSource = dataSource;
        this.silenceMargin = silenceMargin;
    }

    /** Runs a statement that returns rows, within this limit, and reads them. */
    <T> List<T> query(final int seconds, final Preparation preparation, final RowReader<T> reader,
            final Object... parameters) throws IOException {
        try (var connection = this.dataSource.getConnection(); var statement = preparation.on(connection)) {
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

    /** All of a failure of {@link #query} that may be logged: a database driver's message can name the user. */
    static String sqlState(final IOException failure) {
        return ((SQLException) Objects.requireNonNull(failure.getCause())).getSQLState();
    }

    /** The column {@code sha256} of the current row. */
    static Digest sha256(final ResultSet row) throws SQLException {
        return new Digest(DigestAlgorithm.SHA256, row.getString("sha256"));
    }

    /** A SHA-256 of the current row that can be NULL. */
    static Optional<Digest> optionalSha256(final ResultSet row, final String column) throws SQLException {
        return Optional.ofNullable(row.getString(column)).map(hex -> new Digest(DigestAlgorithm.SHA256, hex));
    }

    /** A time of the current row. */
    static Instant instant(final ResultSet row, final String column) throws SQLException {
        return row.getObject(column, OffsetDateTime.class).toInstant();
    }

    /**
     * Prepares one statement. A caller writes {@code prepareStatement} with its constant itself, where SpotBugs can see
     * that no input is part of the SQL.
     */
    @FunctionalInterface
    interface Preparation {
        PreparedStatement on(Connection connection) throws SQLException;
    }

    /** Reads the current row. */
    @FunctionalInterface
    interface RowReader<T> {
        T read(ResultSet row) throws SQLException;
    }
}
