package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.URL;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import de.vptr.nucleus.app.fill.LogCapture;
import de.vptr.nucleus.app.fill.WireClient;
import de.vptr.nucleus.app.store.IndexTables;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;

/**
 * What a test of the repository endpoint needs: the upstream, the log, clients, and an index that is empty before and
 * after each test. The test names {@link RepositoryUpstream} as its test resource.
 */
abstract class RepositoryRequests {

    /** The header fields of a refusal. */
    static final Map<String, String> REFUSED = Map.of("cache-control", "no-store", "content-length", "0");

    @SuppressWarnings("NullAway.Init") // Set by the test resource, see RepositoryUpstream.inject.
    RepositoryUpstream upstream;

    @Inject
    AgroalDataSource dataSource;

    @TestHTTPResource("/")
    URL url;

    /** What is logged during the test. */
    LogCapture log;
    /** Every client of a test, closed after it. */
    private final List<WireClient> clients = new ArrayList<>();

    @BeforeEach
    void open() throws SQLException {
        IndexTables.empty(this.dataSource);
        this.upstream.reset();
        this.log = new LogCapture();
    }

    @AfterEach
    void close() throws IOException, SQLException {
        for (final var client : this.clients) {
            client.close();
        }
        this.clients.clear();
        this.log.close();
        IndexTables.empty(this.dataSource);
    }

    /** Checks that a GET of this path gets an empty refusal with this status line. */
    void assertRefused(final String status, final String path) throws IOException {
        final var client = this.connect();
        client.request("GET", path);
        final var response = client.response();
        assertEquals(status, response.status());
        assertEquals(REFUSED, response.headers());
    }

    /** Waits until an entry that starts with this text is logged. */
    void awaitLogged(final String start) {
        // The line can follow the response; the timeout of the class ends a wait for one that never comes.
        while (this.log.entries().stream().noneMatch(entry -> entry.startsWith(start))) {
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(1));
        }
    }

    /** A new client, closed after the test. */
    WireClient connect() throws IOException {
        final var client = new WireClient(this.url.getPort());
        this.clients.add(client);
        return client;
    }
}
