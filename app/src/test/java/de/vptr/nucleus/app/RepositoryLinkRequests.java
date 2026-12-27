package de.vptr.nucleus.app;

import java.sql.SQLException;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import de.vptr.nucleus.app.store.IndexTables;
import io.agroal.api.AgroalDataSource;

/** {@link LinkRequests} to the repositories of {@link RepositoryUpstream}, each with a clean start. */
abstract class RepositoryLinkRequests extends LinkRequests {

    @SuppressWarnings("NullAway.Init") // Set by the test resource, see RepositoryUpstream.inject.
    RepositoryUpstream upstream;

    @Inject
    AgroalDataSource dataSource;

    @BeforeEach
    void open() throws SQLException {
        IndexTables.empty(this.dataSource);
        this.upstream.reset();
    }

    @AfterEach
    void close() throws SQLException {
        IndexTables.empty(this.dataSource);
    }
}
