package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The real p2 director against nucleus, with repositories that the tests generate. */
class P2DirectorIT {

    private static final String REPOSITORY = Nucleus.p2(Behaviour.PLAIN);

    /** The director's exit code for a failure. */
    private static final int FAILED = 13;

    /** The request in a line of nucleus's access log. */
    private static final Pattern REQUEST = Pattern.compile("\"([A-Z]+ \\S+) HTTP/1\\.1\" ");

    /** What the director prints for a download that ends before its declared length. */
    private static final String CUT_OFF = "IOException: fixed content-length: ";

    /** What the director asks the server's root once for each install, whatever the repository's path is. */
    private static final String ROOT = "HEAD /";

    private static Upstream upstream;
    private static Nucleus nucleus;
    private static DirectorClient director;

    @BeforeAll
    static void start() throws IOException, InterruptedException {
        // As in MavenIT, Ryuk removes the containers and the network.
        final var network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        director = new DirectorClient(network, new Registry(network), upstream);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void listsWhatTheUpstreamHas(final boolean packed) throws IOException, InterruptedException {
        final var site = published(packed ? P2Site.packed() : P2Site.plain());
        final var direct = director.list(direct(Behaviour.PLAIN, site.directory()));
        final var before = requests().size();

        final var through = director.list(through(REPOSITORY, site.directory()));

        assertEquals(Set.of(site.unit()), units(direct), direct.output());
        assertEquals(units(direct), units(through), through.output());
        assertServed(site.directory() + "/content.jar", through);
        assertStayedBelow(REPOSITORY, before, 0);
        // nucleus passes the index on and serves no XZ, so p2 has to go on to the JAR.
        assertEquals(packed, requests().stream().skip(before).anyMatch(request -> request.endsWith("/content.xml.xz")),
                through.output());
    }

    @Test
    void installsTheUpstreamsBytes() throws IOException, InterruptedException {
        final var site = published(P2Site.packed());
        final var direct = director.install(direct(Behaviour.PLAIN, site.directory()), site.id());
        final var before = requests().size();

        final var through = director.install(through(REPOSITORY, site.directory()), site.id());

        assertInstalled(direct, site);
        assertInstalled(through, site);
        assertStayedBelow(REPOSITORY, before, 1);
    }

    /** A child that no configured repository covers is not asked for, by nucleus or by the director. */
    @Test
    void keepsCompositeChildrenInside() throws IOException, InterruptedException {
        final var covered = published(P2Site.packed());
        final var uncovered = published(P2Site.packed());
        final var composite = P2Site.newDirectory();
        P2Site.composite(composite, List.of(direct(Behaviour.PLAIN, covered.directory()), "https://outside:"
                + UpstreamServer.PORT + "/" + Behaviour.PLAIN.segment() + "/" + uncovered.directory() + "/"))
                .forEach(upstream::publish);
        final var outside = askedOutside();
        final var before = requests().size();

        final var through = director.list(through(REPOSITORY, composite));

        assertEquals(Set.of(covered.unit()), units(through), through.output());
        assertEquals(outside, askedOutside(), through.output());
        // The director could also ask the upstream itself, which nucleus's log would not show.
        assertServed(covered.directory() + "/content.jar", through);
        assertServed(covered.directory() + "/artifacts.jar", through);
        assertStayedBelow(REPOSITORY, before, 0);

        // Without nucleus the director asks the other host, so the record would show it.
        final var direct = director.list(direct(Behaviour.PLAIN, composite));
        assertEquals(Set.of(covered.unit(), uncovered.unit()), units(direct), direct.output());
        assertTrue(askedOutside() > outside, direct.output());
    }

    @Test
    void cutsOffWrongByte() throws IOException, InterruptedException {
        assertCutOff(Behaviour.CORRUPT, "Security event, no content: UntrustedContentException");
    }

    /** Without p2's own checks, only a transfer that p2 takes for failed keeps the bundle out. */
    @Test
    void installsWrongByteWithoutNucleus() throws IOException, InterruptedException {
        final var site = published(P2Site.unreadable());

        final var install = director.installUnchecked(direct(Behaviour.CORRUPT, site.directory()), site.id());

        assertEquals(0, install.exitCode(), install.output());
        final var installed = install.sha256(DirectorClient.installed(site.fileName()));
        assertTrue(installed.isPresent(), install.output());
        assertNotEquals(Optional.of(site.sha256()), installed, install.output());
    }

    @Test
    void cutsOffWhatTheUpstreamCutsShort() throws IOException, InterruptedException {
        assertCutOff(Behaviour.TRUNCATED, "No content: BrokenBodyException");
    }

    @Test
    void installsFromTheStoreWhileTheUpstreamIsSilent() throws IOException, InterruptedException {
        final var site = published(P2Site.packed());
        final var url = through(REPOSITORY, site.directory());
        assertInstalled(director.install(url, site.id()), site);
        final var before = requests().size();

        // A paused upstream answers nothing, so the install fails if nucleus lacks a document or the bundle.
        final var second = upstream.whilePaused(() -> director.install(url, site.id()));

        assertInstalled(second, site);
        assertStayedBelow(REPOSITORY, before, 1);
    }

    private static P2Site published(final P2Site site) {
        site.files().forEach(upstream::publish);
        return site;
    }

    private static String direct(final Behaviour behaviour, final String directory) {
        return "https://upstream:" + UpstreamServer.PORT + "/" + behaviour.segment() + "/" + directory + "/";
    }

    private static String through(final String repository, final String directory) {
        return "https://" + Registry.ADDRESS + "/" + repository + "/" + directory + "/";
    }

    private static Set<String> units(final Execution list) {
        assertEquals(0, list.exitCode(), list.output());
        return list.output().lines().filter(line -> line.startsWith(P2Site.ID_PREFIX)).collect(Collectors.toSet());
    }

    private static long askedOutside() {
        return upstream.requests().stream().filter(line -> line.startsWith("outside:")).count();
    }

    private static void assertInstalled(final Execution install, final P2Site site)
            throws IOException, InterruptedException {
        assertEquals(0, install.exitCode(), install.output());
        assertEquals(Optional.of(site.sha256()), install.sha256(DirectorClient.installed(site.fileName())),
                install.output());
    }

    /** Asserts that the director got this file from nucleus. */
    private static void assertServed(final String path, final Execution run) throws InterruptedException {
        assertTrue(nucleus.logLines(Nucleus.request(REPOSITORY, path, 200), 1) > 0, run.output());
    }

    /** Returns the requests that nucleus's access log shows. */
    private static List<String> requests() {
        return nucleus.log().lines().flatMap(line -> REQUEST.matcher(line).results()).map(result -> result.group(1))
                .toList();
    }

    /**
     * Asserts that each request after the first so many of the access log is below the repository's path, but for
     * {@link #ROOT}, which there is this often. A line can follow the response, so it waits for those of the root.
     */
    private static void assertStayedBelow(final String repository, final int before, final int roots)
            throws InterruptedException {
        nucleus.logLines("\"" + ROOT + " HTTP/1.1\" ",
                (int) requests().stream().limit(before).filter(ROOT::equals).count() + roots);
        final var made = requests().stream().skip(before).toList();
        assertFalse(made.isEmpty(), "no request");
        assertEquals(roots, made.stream().filter(ROOT::equals).count(), made.toString());
        assertTrue(made.stream().filter(request -> !ROOT.equals(request))
                .allMatch(request -> request.split(" ", -1)[1].startsWith("/" + repository + "/")), made.toString());
    }

    /**
     * An install fails because nucleus cut off a response that it had begun with 200, and does not install the bundle.
     * p2's own checks are off, as in {@link #installsWrongByteWithoutNucleus}, so they are not what fails it. The
     * director asks for the bundle once.
     */
    private static void assertCutOff(final Behaviour behaviour, final String event)
            throws IOException, InterruptedException {
        final var site = published(P2Site.unreadable());
        final var repository = Nucleus.p2(behaviour);
        final var before = requests().size();

        final var install = director.installUnchecked(through(repository, site.directory()), site.id());

        assertEquals(FAILED, install.exitCode(), install.output());
        assertTrue(install.output().contains(CUT_OFF), install.output());
        assertEquals(Optional.empty(), install.sha256(DirectorClient.installed(site.fileName())), install.output());
        nucleus.assertCutOff("p2 director", repository, site.bundlePath(), site.cachedPath(), event);
        assertStayedBelow(repository, before, 1);
        assertEquals(1, nucleus.logLines(Nucleus.request(repository, site.bundlePath(), 200), 1), install.output());
    }
}
