package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.RepositoryUpstream.JSON_PAGE;
import static de.vptr.nucleus.app.RepositoryUpstream.PYPI;
import static de.vptr.nucleus.app.RepositoryUpstream.PYPI_PROXY;
import static de.vptr.nucleus.app.RepositoryUpstream.entry;
import static de.vptr.nucleus.app.RepositoryUpstream.packageName;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Optional;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The links in a PyPI page are those of the {@code publicUrl}, whatever the request that fetched it says. */
@QuarkusTest
@TestProfile(ForgedHeadersTest.UntrustedPeer.class)
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PypiLinksTest extends RepositoryLinkRequests {

    @ParameterizedTest
    @MethodSource("forgedHeaders")
    void forwardingHeadersChangeNoLink(final String forged) throws IOException {
        final var name = packageName();
        final var file = name + "-1.0.tar.gz";
        this.upstream.publishProject(name, file, new byte[1], new byte[2]);
        final var link = PYPI + name + "/" + file;
        // Each is the first request for its representation, so it is the one that writes the page.
        for (final var accept : new String[] { JSON_PAGE, "text/html" }) {
            final var response = this.getTarget("/pypi/" + name + "/", ACCEPTED_HOST, "Accept: " + accept, forged);
            assertTrue(response.startsWith("HTTP/1.1 200 ") && response.contains("\"" + link), response);
            assertFalse(response.contains(FORGED_NAME), response);
        }
    }

    @ParameterizedTest
    @MethodSource("forgedHeaders")
    void forwardingHeadersChangeNoProxyIndexLink(final String forged) throws IOException {
        final var name = packageName();
        final var file = name + "-1.0.tar.gz";
        this.upstream.publishPage(name,
                entry(this.upstream.pypiFiles() + "ab/cd/", file, new byte[1], Optional.empty()));

        final var response = this.getTarget("/pypi-proxy/" + name + "/", ACCEPTED_HOST, "Accept: " + JSON_PAGE, forged);

        assertTrue(response.startsWith("HTTP/1.1 200 ")
                && response.contains("\"" + PYPI_PROXY + "-/files/ab/cd/" + file + "\""), response);
        assertFalse(response.contains(FORGED_NAME), response);
    }
}
