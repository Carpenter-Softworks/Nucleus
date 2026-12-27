package de.vptr.nucleus.app.fixture;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.runtime.JdbcDriver;
import io.quarkus.flyway.FlywayDataSource;

/** Deliberate violations of the fence around SQL, never scanned as production code and never run. */
public final class SqlFixture {

    private SqlFixture() {
    }

    public static Object dataSource(final DataSource source) {
        return source;
    }

    public static Object agroalDataSource(final AgroalDataSource source) {
        return source;
    }

    public static Object connection(final Connection connection) {
        return connection;
    }

    /** Uses a connection without naming its type. */
    public static void connectionViaInference(final Source source) throws SQLException {
        final var connection = source.open();
        connection.commit();
    }

    public static Object driver(final PGSimpleDataSource source) {
        return source;
    }

    public static Object migrations(final Flyway flyway) {
        return flyway;
    }

    public static Object quarkusAgroal(final JdbcDriver qualifier) {
        return qualifier;
    }

    public static Object quarkusFlyway(final FlywayDataSource qualifier) {
        return qualifier;
    }

    /** Only {@code SQLException} itself is allowed, not what extends it. */
    public static Object sqlExceptionSubtype(final SQLTimeoutException failure) {
        return failure;
    }

    /** No violation: the SQL state of a failure may be read anywhere. */
    public static String sqlException(final SQLException failure) {
        return failure.getSQLState();
    }

    /** Hands out a connection. */
    @FunctionalInterface
    public interface Source {
        Connection open() throws SQLException;
    }
}
