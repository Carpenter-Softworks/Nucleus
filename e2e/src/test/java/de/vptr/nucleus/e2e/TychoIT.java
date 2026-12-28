package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Optional;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A real Tycho build against nucleus, with repositories that the tests generate. */
class TychoIT {

    /** The Maven repository that denies nothing. */
    private static final String MAVEN = Behaviour.PLAIN.segment();

    /** Maven's exit code for a failed build. */
    private static final int FAILED = 1;

    /** What Tycho's transport says of a download that ends before its declared length. */
    private static final String CUT_OFF = "closed: fixed content-length: ";

    /** Tycho leaves a file without a byte where the download of a bundle failed. */
    private static final Optional<String> NOTHING = Optional.of(Library.checksum("SHA-256", new byte[0]));

    /**
     * Without it, Tycho takes a bundle from a Maven repository where the documents name its coordinates and repository.
     */
    private static final String FROM_P2 = "-Dtycho.p2.transport.mavenmirror.enabled=false";

    private static Upstream upstream;
    private static Nucleus nucleus;
    private static TychoClient tycho;

    @BeforeAll
    static void start() throws IOException, InterruptedException {
        // As in MavenIT, Ryuk removes the containers and the network.
        final var network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        tycho = new TychoClient(network, new Registry(network));
    }

    @Test
    void buildsWithTheUpstreamsBundle() throws IOException, InterruptedException {
        final var site = P2Site.packed().published(upstream);
        final var repository = Nucleus.p2(Behaviour.PLAIN);

        final var build = tycho.build(MAVEN, repository, site);

        assertBuiltWith(build, site);
        assertEquals(1, nucleus.logLines(Nucleus.request(repository, site.bundlePath(), 200), 1), build.output());
        assertEquals(1, upstream.asked(Behaviour.PLAIN, site.bundlePath()), build.output());
    }

    @Test
    void cutsOffWrongByte() throws IOException, InterruptedException {
        final var site = P2Site.packed().published(upstream);
        final var repository = Nucleus.p2(Behaviour.CORRUPT);

        final var build = tycho.build(MAVEN, repository, site);

        assertEquals(FAILED, build.exitCode(), build.output());
        assertTrue(build.output().contains(CUT_OFF), build.output());
        assertEquals(NOTHING, build.sha256(TychoClient.stored(site)), build.output());
        nucleus.assertCutOff("Tycho", repository, site.bundlePath(), site.cachedPath(),
                "Security event, no content: UntrustedContentException");
        assertEquals(1, nucleus.logLines(Nucleus.request(repository, site.bundlePath(), 200), 1), build.output());
    }

    /**
     * A deny rule of a p2 repository does not keep a bundle from a build that can take it from Maven, unless the Maven
     * repository denies its Maven coordinates too.
     */
    @Test
    void takesDeniedBundleFromMavenUnlessItIsDeniedThereToo() throws IOException, InterruptedException {
        final var site = P2Site.withCoordinates(Nucleus.DENIED_BUNDLE).published(upstream);
        site.mavenFiles().forEach(upstream::publish);
        final var fromP2 = "/" + Nucleus.P2_DENIED + "/" + site.bundlePath() + " ";

        final var build = tycho.build(MAVEN, Nucleus.P2_DENIED, site);

        assertBuiltWith(build, site);
        final var fromMaven = Nucleus.request(MAVEN, site.mavenPath(), 200);
        assertEquals(1, nucleus.logLines(fromMaven, 1), build.output());
        assertEquals(0, nucleus.logLines(fromP2, 0), build.output());

        final var flagged = tycho.build(MAVEN, Nucleus.P2_DENIED, site, FROM_P2);

        assertRefused(flagged, site, 1);
        // The build with the flag did not ask Maven: the line is the first build's.
        assertEquals(1, nucleus.logLines(fromMaven, 1), flagged.output());

        final var refused = tycho.build(Nucleus.MAVEN_DENIED, Nucleus.P2_DENIED, site);

        assertRefused(refused, site, 2);
        // Tycho asks for the versions first, and the rule covers them too.
        final var versions = Nucleus.request(Nucleus.MAVEN_DENIED, site.mavenMetadataPath(), 403);
        assertTrue(nucleus.logLines(versions, 1) > 0, refused.output());
    }

    private static void assertBuiltWith(final Execution build, final P2Site site)
            throws IOException, InterruptedException {
        assertEquals(0, build.exitCode(), build.output());
        assertEquals(Optional.of(site.sha256()), build.sha256(TychoClient.stored(site)), build.output());
    }

    /** Asserts that a build failed without the bundle, which nucleus denied for the so many-th time. */
    private static void assertRefused(final Execution build, final P2Site site, final int times)
            throws IOException, InterruptedException {
        assertEquals(FAILED, build.exitCode(), build.output());
        assertEquals(NOTHING, build.sha256(TychoClient.stored(site)), build.output());
        assertEquals(times, nucleus.logLines(Nucleus.request(Nucleus.P2_DENIED, site.bundlePath(), 403), times),
                build.output());
        assertEquals(0, upstream.asked(Behaviour.PLAIN, site.bundlePath()), build.output());
    }
}
