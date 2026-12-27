package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.P2Documents.publishDocument;
import static de.vptr.nucleus.app.P2Documents.unpacked;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/**
 * The locations in a p2 document are those of the {@code publicUrl}, whatever the request that fetched it says.
 */
@QuarkusTest
@TestProfile(ForgedHeadersTest.UntrustedPeer.class)
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class P2LinksTest extends RepositoryLinkRequests {

    @ParameterizedTest
    @MethodSource("forgedHeaders")
    void forwardingHeadersChangeNoLocation(final String forged) throws IOException {
        publishDocument(this.upstream, "p2/", "compositeContent", true,
                "<repository><children><child location='a'/></children></repository>");
        // The first request for the document, so it is the one that rewrites it.
        final var response = this.getTarget("/p2/compositeContent.jar", ACCEPTED_HOST, forged);
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertFalse(response.contains(FORGED_NAME), response);
        final var document = unpacked(response.substring(response.indexOf("\r\n\r\n") + 4));
        assertTrue(document.contains("location=\"https://npm.example.org/p2/a/\""), document);
        assertFalse(document.contains(FORGED_NAME), document);
    }
}
