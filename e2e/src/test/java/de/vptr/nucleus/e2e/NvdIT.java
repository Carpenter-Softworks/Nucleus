package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Real dependency-check against nucleus, with NVD feeds that the tests generate. The names of the feeds are fixed, so
 * each test reads a repository that no other test reads.
 */
class NvdIT {

    private static Upstream upstream;
    private static Nucleus nucleus;
    private static NvdClient client;

    @BeforeAll
    static void start() throws IOException, InterruptedException {
        // As in MavenIT, Ryuk removes the containers and the network.
        final var network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        client = new NvdClient(network);
    }

    @Test
    void importsEveryFeed() throws IOException, InterruptedException {
        final var feeds = published("");

        final var update = client.update(Nucleus.nvd(Behaviour.PLAIN), Map.of());

        assertEquals(0, update.exitCode(), update.output());
        assertEquals(feeds.cves(), update.cves(), update.output());
        for (final var feed : feeds.names()) {
            assertEquals(1, upstream.asked(Behaviour.PLAIN, feed), feed);
            // Once for dependency-check, and once by nucleus before the feed, to check it against.
            assertEquals(2, upstream.asked(Behaviour.PLAIN, Feeds.meta(feed)), feed);
        }
        // dependency-check asks for it first, and nucleus answers with a 404 of its own.
        assertEquals(0, upstream.asked(Behaviour.PLAIN, "cache.properties"));
    }

    @Test
    void cutsOffWrongByte() throws IOException, InterruptedException {
        assertCutOff(Behaviour.CORRUPT, "Security event, no content: UntrustedContentException");
    }

    @Test
    void cutsOffWhatTheUpstreamCutsShort() throws IOException, InterruptedException {
        assertCutOff(Behaviour.TRUNCATED, "No content: BrokenBodyException");
    }

    @Test
    void downloadsAgainAfterInterruption() throws IOException, InterruptedException {
        final var feeds = published("");

        final var first = client.update(Nucleus.nvd(Behaviour.INTERRUPTED), Map.of());

        assertNotEquals(0, first.exitCode(), first.output());
        assertEquals(Set.of(), first.cves(), first.output());
        // dependency-check does not retry a download, and gives up on the first that fails. So an update meets the
        // cut-off first answer of only the few feeds that it got to, and it takes many to get through all of them.
        var last = first;
        for (var i = 0; i < feeds.names().size() && last.exitCode() != 0; i++) {
            last = last.again();
        }

        assertEquals(0, last.exitCode(), last.output());
        assertEquals(feeds.cves(), last.cves(), last.output());
        // Once cut off and once whole: nucleus kept nothing of the first.
        for (final var feed : feeds.names()) {
            assertEquals(2, upstream.asked(Behaviour.INTERRUPTED, feed), feed);
        }
    }

    @Test
    void followsRedirectToAnotherHost() throws IOException, InterruptedException {
        final var feeds = published("");

        final var update = client.update(Nucleus.nvd(Behaviour.MOVED), Map.of());

        assertEquals(0, update.exitCode(), update.output());
        assertEquals(feeds.cves(), update.cves(), update.output());
        final var requests = upstream.requests();
        for (final var feed : feeds.names()) {
            for (final var request : List.of("upstream:8443 /" + Behaviour.MOVED.segment() + "/" + feed,
                    "files:8443 /" + Behaviour.PLAIN.segment() + "/" + feed)) {
                assertTrue(requests.contains(request), request);
            }
        }
    }

    @Test
    void readsRestrictedRepositoryWithTokenOnly() throws IOException, InterruptedException {
        final var feeds = published(Nucleus.NVD_RESTRICTED_FILES);
        final var token = nucleus.token();

        final var allowed = client.update(Nucleus.NVD_RESTRICTED, Map.of("NUCLEUS_TOKEN", token));
        final var refused = client.update(Nucleus.NVD_RESTRICTED, Map.of());

        assertFalse(allowed.output().contains(token), "the token was found");
        assertEquals(0, allowed.exitCode(), allowed.output());
        assertEquals(feeds.cves(), allowed.cves(), allowed.output());
        assertNotEquals(0, refused.exitCode(), refused.output());
        assertTrue(refused.output().contains("status code: 401"), refused.output());
        assertEquals(Set.of(), refused.cves(), refused.output());
        nucleus.assertHidesToken("dependency-check", Nucleus.NVD_RESTRICTED + "/" + feeds.names().getFirst());
    }

    /** Publishes a new set of feeds in a directory of the upstream, which is empty or ends in a slash. */
    private static Feeds published(final String directory) {
        final var feeds = new Feeds();
        feeds.files().forEach((name, content) -> upstream.publish(directory + name, content));
        return feeds;
    }

    /**
     * An update fails because nucleus cut off a response that it had begun with 200, and imports nothing: every feed is
     * bad. The event is how nucleus's line about a feed starts.
     */
    private static void assertCutOff(final Behaviour behaviour, final String event)
            throws IOException, InterruptedException {
        final var feeds = published("");
        final var repository = Nucleus.nvd(behaviour);

        final var update = client.update(repository, Map.of());

        assertNotEquals(0, update.exitCode(), update.output());
        assertEquals(Set.of(), update.cves(), update.output());
        // The feeds that dependency-check got cut off. It does not get to all of them: it gives up after the first, and
        // reports a download that it breaks off itself with another reason.
        final var failed = Pattern
                .compile("Error downloading NVD CVE - http://nucleus:8080/" + repository + "/(\\S+) Reason: "
                        + ".*Premature end of Content-Length delimited message body")
                .matcher(update.output()).results().map(match -> match.group(1)).toList();
        assertFalse(failed.isEmpty(), update.output());
        for (final var feed : failed) {
            nucleus.assertCutOff("dependency-check", repository, feed, feeds.cachedPath(feed), event);
        }
    }
}
