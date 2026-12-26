package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.RepositoryUpstream.FULL;
import static de.vptr.nucleus.app.RepositoryUpstream.NPM;
import static de.vptr.nucleus.app.RepositoryUpstream.document;
import static de.vptr.nucleus.app.RepositoryUpstream.packageName;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import de.vptr.nucleus.app.store.IndexTables;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The links in an npm document are those of the {@code publicUrl}, whatever the request that fetched it says. */
@QuarkusTest
@TestProfile(ForgedHeadersTest.UntrustedPeer.class)
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NpmLinksTest extends LinkRequests {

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

    @ParameterizedTest
    @MethodSource("forgedHeaders")
    void forwardingHeadersChangeNoLink(final String forged) throws IOException {
        final var name = packageName();
        this.upstream.publishPackage(name, "1.0.0");
        // The first request for the package, so it is the one that rewrites the document.
        final var response = this.getTarget("/npm/" + name, ACCEPTED_HOST, forged);
        final var expected = new String(document(name, FULL, NPM, "1.0.0"), StandardCharsets.US_ASCII);
        assertTrue(response.startsWith("HTTP/1.1 200 ") && response.endsWith("\r\n\r\n" + expected), response);
        assertFalse(response.contains(FORGED_NAME), response);
    }
}
