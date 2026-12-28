package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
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

    /** dependency-check's exit code for a failure. That of the time limit is 124. */
    private static final int FAILED = 8;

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
        final var feeds = published("", new Feeds());

        final var update = client.update(Nucleus.nvd(Behaviour.PLAIN), Map.of());

        assertEquals(0, update.exitCode(), update.output());
        assertEquals(feeds.cves(), client.cves(update), update.output());
        for (final var feed : feeds.names()) {
            assertEquals(1, upstream.asked(Behaviour.PLAIN, feed), feed);
            // Once for dependency-check, and once by nucleus before the feed, to check it against.
            assertEquals(2, upstream.asked(Behaviour.PLAIN, Feeds.meta(feed)), feed);
        }
        // dependency-check asks for it first, and nucleus answers with a 404 of its own.
        final var missing = "\"GET /" + Nucleus.nvd(Behaviour.PLAIN) + "/cache.properties HTTP/1.1\" 404 ";
        assertTrue(nucleus.logWith(missing).contains(missing), missing);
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
        // Two large feeds, so two answers to cut off: the upstream sends the others whole.
        final var feeds = published("", new Feeds(2));

        var last = client.update(Nucleus.nvd(Behaviour.INTERRUPTED), Map.of());

        assertEquals(FAILED, last.exitCode(), last.output());
        final var imported = client.cves(last);
        for (final var feed : feeds.large()) {
            assertFalse(imported.contains(feeds.cve(feed)), last.output());
        }
        // dependency-check does not retry a download, and gives up on the first that fails. Each update that fails has
        // met the cut-off first answer of a large feed, so there is at most one for each of them.
        for (var i = 0; i < feeds.large().size() && last.exitCode() != 0; i++) {
            assertTrue(last.output().contains(Nucleus.CUT_OFF), last.output());
            last = last.again();
        }

        assertEquals(0, last.exitCode(), last.output());
        assertEquals(feeds.cves(), client.cves(last), last.output());
        // Once cut off and once whole: nucleus kept nothing of the first.
        for (final var feed : feeds.large()) {
            assertEquals(2, upstream.asked(Behaviour.INTERRUPTED, feed), feed);
        }
    }

    @Test
    void followsRedirectToAnotherHost() throws IOException, InterruptedException {
        final var feeds = published("", new Feeds());

        final var update = client.update(Nucleus.nvd(Behaviour.MOVED), Map.of());

        assertEquals(0, update.exitCode(), update.output());
        assertEquals(feeds.cves(), client.cves(update), update.output());
        final var requests = upstream.requests();
        for (final var feed : feeds.names()) {
            assertEquals(1, upstream.asked(Behaviour.MOVED, feed), feed);
            final var redirected = "files:" + UpstreamServer.PORT + " /" + Behaviour.PLAIN.segment() + "/" + feed;
            assertTrue(requests.contains(redirected), redirected);
        }
    }

    @Test
    void readsRestrictedRepositoryWithTokenOnly() throws IOException, InterruptedException {
        final var feeds = published(Nucleus.NVD_RESTRICTED_FILES, new Feeds());

        final var allowed = client.update(Nucleus.NVD_RESTRICTED, Map.of("NUCLEUS_TOKEN", nucleus.token()));
        final var refused = client.update(Nucleus.NVD_RESTRICTED, Map.of());

        nucleus.assertWithoutToken("dependency-check", allowed.output());
        assertEquals(0, allowed.exitCode(), allowed.output());
        assertEquals(feeds.cves(), client.cves(allowed), allowed.output());
        assertEquals(FAILED, refused.exitCode(), refused.output());
        assertTrue(refused.output().contains("status code: 401"), refused.output());
        assertEquals(Set.of(), client.cves(refused), refused.output());
        nucleus.assertHidesToken("dependency-check", Nucleus.NVD_RESTRICTED + "/" + feeds.names().getFirst());
    }

    /** Publishes a set of feeds in a directory of the upstream, which is empty or ends in a slash. */
    private static Feeds published(final String directory, final Feeds feeds) {
        feeds.files().forEach((name, content) -> upstream.publish(directory + name, content));
        return feeds;
    }

    /**
     * An update fails because nucleus cut off a response that it had begun with 200, and imports nothing: every feed is
     * bad. The event is how nucleus's line about a feed starts.
     */
    private static void assertCutOff(final Behaviour behaviour, final String event)
            throws IOException, InterruptedException {
        final var feeds = published("", new Feeds());
        final var repository = Nucleus.nvd(behaviour);

        final var update = client.update(repository, Map.of());

        assertEquals(FAILED, update.exitCode(), update.output());
        assertEquals(Set.of(), client.cves(update), update.output());
        // The feeds that dependency-check got cut off. It does not get to all of them: it gives up after the first, and
        // reports a download that it breaks off itself with another reason.
        final var failed =
                Pattern.compile("Error downloading NVD CVE - http://nucleus:8080/" + repository + "/(\\S+) Reason: .*"
                        + Nucleus.CUT_OFF).matcher(update.output()).results().map(match -> match.group(1)).toList();
        assertFalse(failed.isEmpty(), update.output());
        for (final var feed : failed) {
            nucleus.assertCutOff("dependency-check", repository, feed, feeds.cachedPath(feed), event);
        }
    }
}
