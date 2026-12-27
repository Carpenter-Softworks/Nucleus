package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;

/** What the tests of the formats' repositories set up at a {@link TestUpstream}, and check of what it was asked. */
public final class UpstreamChecks {

    private UpstreamChecks() {
    }

    /**
     * As {@link TestUpstream#serving}, but the body of the answer for this path never ends: after the head given for
     * it, one byte follows another. The latch is counted down once the client is gone, so only a client that closes the
     * connection gets the server past it.
     */
    public static TestUpstream trickling(final String path, final String head, final Map<String, String> answers,
            final CountDownLatch gone) throws IOException {
        return TestUpstream.byHead((request, out) -> {
            final var requested = TestUpstream.requested(request);
            if (requested.equals(path)) {
                try {
                    TestUpstream.trickle(out, head, "<", Duration.ofMillis(50));
                } finally {
                    gone.countDown();
                }
            }
            TestUpstream.send(out, answers.getOrDefault(requested, TestUpstream.status(404)));
        });
    }

    /** This path of the server as an upstream with a login. */
    public static Upstream withLogin(final TestUpstream server, final String path, final Set<String> credentialPaths,
            final Set<String> allowedHosts) {
        final var plain = TestUpstream.upstream(server.url("localhost", path));
        return new Upstream(plain.url(), Optional.of(new Credentials("user", new Secret("password"), false)),
                credentialPaths, allowedHosts, plain.privateAddresses(), plain.authorities(), plain.tokenHost());
    }

    /** The first request carried a login, and the last one asked for this path, with the login or without. */
    public static void assertLogin(final TestUpstream server, final String last, final boolean sent) {
        final var requests = server.requests();
        assertTrue(requests.getFirst().contains("Authorization:"));
        assertEquals(last, TestUpstream.requested(requests.getLast()));
        assertEquals(sent, requests.getLast().contains("Authorization:"));
    }

    /** None of the server's requests carried a login. */
    public static void assertNoLogin(final TestUpstream server) {
        assertTrue(server.requests().stream().noneMatch(head -> head.contains("Authorization:")));
    }

    /** The paths that the requests so far asked for. */
    public static List<String> paths(final TestUpstream server) {
        return server.requests().stream().map(TestUpstream::requested).toList();
    }
}
