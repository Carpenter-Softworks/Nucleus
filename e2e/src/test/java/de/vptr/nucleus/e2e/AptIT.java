package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.Network;

/**
 * Real apt against nucleus, with packages and signed suites that the tests generate. Each test has a suite and packages
 * of its own, except the denied package, which two tests publish, and each client is a new container. An index is
 * packed with XZ alone unless a test says otherwise.
 */
class AptIT {

    private static final int CONTENT = 128 * 1024;

    /** What apt prints when nucleus cuts off a response that it reads. */
    private static final String APT_CUT_OFF = "Error reading from server. Remote end closed connection";

    /** What nucleus logs when it cuts off a package with a wrong byte. */
    private static final String WRONG_BYTE = "Security event, no content: UntrustedContentException";

    /** How often apt 3.0.4 tries one file on a mirror before it goes on: once, and three more times. */
    private static final int TRIES = 4;

    /** Longer than the {@code ttl} of the apt repositories, so that nucleus asks for an {@code InRelease} again. */
    private static final Duration PAST_TTL = Duration.ofMillis(5500);

    /** The archive in a list of mirrors: the upstream's good files, asked directly, past nucleus. */
    private static final String ARCHIVE =
            "https://" + Upstream.ELSEWHERE + ":" + UpstreamServer.PORT + "/" + Behaviour.PLAIN.segment();

    private static Network network;
    private static Upstream upstream;
    private static Nucleus nucleus;
    private static ClearSigned key;
    /** Only builds packages. */
    private static AptClient builder;
    private static String architecture;

    @BeforeAll
    static void start() throws IOException, InterruptedException, GeneralSecurityException {
        // As in MavenIT, Ryuk removes the containers and the network.
        network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        key = new ClearSigned();
        builder = new AptClient(network);
        architecture = builder.architecture();
        assertEquals("3.0.4", builder.version(),
                "ADR-32 in docs/decisions.md names apt's version: change it with the image");
    }

    /** The second client finds everything in the store: the upstream is asked for the list that can change alone. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void installsAndKeeps(final boolean byHash) throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var made = built("p");
        final var suite = new AptSuite(architecture, byHash, AptSuite.Index.XZ);
        final var index = suite.publish(upstream, key, made).getFirst();

        assertInstalled(client(repository, suite), made);

        assertEquals(1, upstream.asked(Behaviour.PLAIN, suite.inRelease()));
        assertEquals(1, upstream.asked(Behaviour.PLAIN, made.path()));
        assertOnlyAskedFor(suite, index);
        assertOnlyChecked(repository, made);

        Thread.sleep(PAST_TTL);
        final var before = upstream.requests().size();
        assertInstalled(client(repository, suite), made);
        final var after = upstream.requests();
        assertEquals(
                List.of("upstream:" + UpstreamServer.PORT + " /" + Behaviour.PLAIN.segment() + "/" + suite.inRelease()),
                after.subList(before, after.size()));
    }

    /** As the archive of NVIDIA's container toolkit has it, which gives a SHA-256 only for its packages. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void installsWhereInReleaseGivesSha512Alone(final boolean byHash)
            throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var made = built("p");
        final var suite = new AptSuite(architecture, byHash, AptSuite.Index.XZ).withSha512Alone();
        final var index = suite.publish(upstream, key, made).getFirst();
        assertEquals(byHash, index.contains("/by-hash/SHA512/"), index);

        assertInstalled(client(repository, suite), made);

        assertOnlyAskedFor(suite, index);
        assertOnlyChecked(repository, made);
    }

    /** nucleus cuts off the package with the wrong byte after a 200, and apt still gets the others. */
    @Test
    void cutsOffWrongByte() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.SPOILED);
        final var spoiled = built(UpstreamServer.SPOILED_PREFIX);
        final var first = built("t");
        final var second = built("u");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        suite.publish(upstream, key, spoiled, first, second);
        final var client = client(repository, suite);
        assertSucceeded(client.update());

        final var install = client.install(spoiled, first, second);

        assertEquals(100, install.exitCode(), install.output());
        assertTrue(install.output().contains(APT_CUT_OFF), install.output());
        assertFalse(install.output().contains("Hash Sum mismatch"), install.output());
        assertEquals(Optional.empty(), install.sha256(AptClient.ARCHIVES + spoiled.fileName()), install.output());
        assertEquals(Optional.empty(), install.sha256(spoiled.installedFile()), install.output());
        for (final var other : List.of(first, second)) {
            assertEquals(Optional.of(other.sha256()), install.sha256(AptClient.ARCHIVES + other.fileName()),
                    install.output());
            assertEquals(1, upstream.asked(Behaviour.SPOILED, other.path()), install.output());
        }
        nucleus.assertCutOff("apt", repository, spoiled.path(), spoiled.cachedPath(), WRONG_BYTE);
        // nucleus asks the upstream again each time.
        assertEquals(TRIES, upstream.asked(Behaviour.SPOILED, spoiled.path()), install.output());
    }

    /** apt tries again within the one install, and nucleus kept nothing of the first download. */
    @Test
    void downloadsAgainAfterInterruption() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.INTERRUPTED);
        final var made = built("p");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        suite.publish(upstream, key, made);

        final var client = client(repository, suite);
        client.reportDownloads();
        assertSucceeded(client.update());
        final var install = client.install(made);

        assertTrue(install.output().replace("%20", " ").contains(APT_CUT_OFF), install.output());
        assertInstalled(install, made);
        assertEquals(2, upstream.asked(Behaviour.INTERRUPTED, made.path()));
        assertEquals(2, nucleus.logLines(Nucleus.request(repository, made.path(), 200), 2));
        nucleus.assertCutOff("apt", repository, made.path(), made.cachedPath(), "No content: BrokenBodyException");
    }

    /** nucleus has no index patches, so apt takes the whole {@code Packages} of the changed suite. */
    @Test
    void updatesWithoutIndexPatches() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var first = built("p");
        final var second = built("q");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ, AptSuite.Index.PATCHES);
        suite.publish(upstream, key, first);
        final var client = client(repository, suite);
        assertSucceeded(client.update());

        Thread.sleep(PAST_TTL);
        final var indexes = suite.publish(upstream, key, first, second);
        assertSucceeded(client.update());

        assertInstalled(client.install(second), second);
        assertEquals(2, upstream.asked(Behaviour.PLAIN, suite.inRelease()));
        assertEquals(1, upstream.asked(Behaviour.PLAIN, indexes.get(0)));
        // apt asked for the patches, and nucleus answered without asking the upstream.
        final var patches = Nucleus.request(repository, indexes.get(1), 404);
        assertTrue(nucleus.logWith(patches).contains(patches), patches);
        assertTrue(upstream.requests().stream().noneMatch(line -> line.contains(suite.directory() + "Packages.diff/")),
                "the upstream was asked for patches");
    }

    /**
     * apt prefers bzip2, which nucleus does not read: after the 404 it takes GZIP, from which nucleus learns the
     * digests, so the package is checked.
     */
    @Test
    void fallsBackFromBzip2() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var made = built("p");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.BZIP2, AptSuite.Index.GZIP);
        final var indexes = suite.publish(upstream, key, made);

        assertInstalled(client(repository, suite), made);

        final var refused = Nucleus.request(repository, indexes.get(0), 404);
        assertTrue(nucleus.logWith(refused).contains(refused), refused);
        // Its path does not say what it is, so nucleus gets all of it before the 404.
        assertEquals(1, upstream.asked(Behaviour.PLAIN, indexes.get(0)));
        assertEquals(1, upstream.asked(Behaviour.PLAIN, indexes.get(1)));
        assertOnlyChecked(repository, made);
    }

    @Test
    void servesStoredCopiesWithoutUpstream() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.UNAVAILABLE);
        final var made = built("p");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        final var index = suite.publish(upstream, key, made).getFirst();
        assertInstalled(client(repository, suite), made);

        Thread.sleep(PAST_TTL);
        assertInstalled(client(repository, suite), made);

        // Asked again, and answered with a 503: nucleus says that it serves what it has.
        final var stored = "Refresh failed, serving the copy of";
        final var log = nucleus.logWith(stored, suite.inRelease());
        assertTrue(
                log.lines().anyMatch(line -> line.contains(stored) && line.contains("path=" + suite.inRelease() + "]")),
                log);
        assertEquals(2, upstream.asked(Behaviour.UNAVAILABLE, suite.inRelease()));
        assertEquals(1, upstream.asked(Behaviour.UNAVAILABLE, index));
        assertEquals(1, upstream.asked(Behaviour.UNAVAILABLE, made.path()));
    }

    /**
     * The {@code InRelease} tells clients to ask for indexes by their hashes, and the archive has no copies there: apt
     * gets a 404 for the hash and asks by name.
     */
    @Test
    void installsWithoutByHashCopies() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var made = built("p");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ).withoutByHashCopies();
        final var index = suite.publish(upstream, key, made).getFirst();

        assertInstalled(client(repository, suite), made);
        assertInstalled(client(repository, suite), made);

        final var missing = Nucleus.request(repository, index, 404);
        assertTrue(nucleus.logWith(missing).contains(missing), missing);
    }

    /** nucleus does not check the signature of an {@code InRelease}: apt does, and takes nothing from a wrong one. */
    @Test
    void aptRefusesAnotherKey() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        final var index = suite.publish(upstream, new ClearSigned(), built("p")).getFirst();

        final var update = client(repository, suite).update();

        assertEquals(100, update.exitCode(), update.output());
        assertTrue(update.output().contains("OpenPGP signature verification failed"), update.output());
        assertTrue(update.output().contains("which is needed to verify signature"), update.output());
        assertEquals(0, upstream.asked(Behaviour.PLAIN, index), update.output());
    }

    @Test
    void refusesDeniedPackage() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var denied = builder.build(Nucleus.APT_DENIED_PACKAGE, content());
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        final var index = suite.publish(upstream, key, denied).getFirst();
        final var client = client(repository, suite);
        assertSucceeded(client.update());
        final var refused = Nucleus.request(repository, denied.path(), 403);
        final var before = nucleus.logLines(refused, 0);

        final var install = client.install(denied);

        assertEquals(100, install.exitCode(), install.output());
        assertTrue(install.output().contains("403  Forbidden"), install.output());
        assertEquals(Optional.empty(), install.sha256(denied.installedFile()), install.output());
        assertEquals(before + 1, nucleus.logLines(refused, (int) before + 1), install.output());
        assertEquals(1, upstream.asked(Behaviour.PLAIN, index));
        assertEquals(0, upstream.asked(Behaviour.PLAIN, denied.path()));
    }

    @Test
    void readsRestrictedRepositoryWithTokenOnly() throws IOException, InterruptedException, GeneralSecurityException {
        final var made = built("p");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        suite.publish(upstream, key, made);
        final var allowed = client(Nucleus.APT_RESTRICTED, suite);
        allowed.logIn(Nucleus.APT_RESTRICTED, nucleus.token());

        final var update = allowed.update();
        final var install = allowed.install(made);
        final var before = upstream.requests();
        final var refused = client(Nucleus.APT_RESTRICTED, suite).update();

        nucleus.assertWithoutToken("apt", update.output() + install.output());
        assertSucceeded(update);
        assertInstalled(install, made);
        assertEquals(100, refused.exitCode(), refused.output());
        assertTrue(refused.output().contains("401  Unauthorized"), refused.output());
        assertEquals(before, upstream.requests(), refused.output());
        nucleus.assertHidesToken("apt", Nucleus.APT_RESTRICTED, made.path());
    }

    /**
     * With a list that names nucleus before the archive, everything goes through nucleus. The suite has an index in
     * bzip2, which apt prefers to GZIP, and index patches. nucleus answers both with a 404, and without the client's
     * settings apt would get them from the archive, and nucleus would learn no digest.
     */
    @Test
    void mirrorsAskNucleusAlone() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var first = built("p");
        final var second = built("q");
        final var suite =
                new AptSuite(architecture, true, AptSuite.Index.BZIP2, AptSuite.Index.GZIP, AptSuite.Index.PATCHES);
        suite.publish(upstream, key, first);
        final var client = mirrored(suite, AptClient.url(repository), ARCHIVE);
        assertInstalled(client, first);

        Thread.sleep(PAST_TTL);
        final var index = suite.publish(upstream, key, first, second).get(1);
        assertInstalled(client, second);

        assertEquals(List.of(),
                upstream.requestsTo(Upstream.ELSEWHERE).stream()
                        .filter(path -> Stream.of(suite.name(), first.name(), second.name()).anyMatch(path::contains))
                        .toList());
        assertEquals(1, upstream.asked(Behaviour.PLAIN, index));
        assertOnlyChecked(repository, first);
        assertOnlyChecked(repository, second);
    }

    /** A refused connection: apt tries each file four times, 7 seconds in all, then asks the archive. */
    @Test
    void mirrorsSkipStoppedNucleus() throws IOException, InterruptedException, GeneralSecurityException {
        final var made = built("p");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        final var index = suite.publish(upstream, key, made).getFirst();
        // Nothing listens on this port, as when nucleus's process is stopped.
        final var stopped = "http://nucleus:8081/" + Nucleus.apt(Behaviour.PLAIN);
        final var client = mirrored(suite, stopped, ARCHIVE);

        final var update = client.update();
        final var install = client.install(made);

        assertSucceeded(update);
        assertInstalled(install, made);
        // The InRelease and then the index, each on its own: apt does not remember that the mirror failed.
        assertEquals(2 * TRIES, failedTries(update, stopped), update.output());
        assertEquals(TRIES, failedTries(install, stopped), install.output());
        assertAskedArchive(suite.inRelease(), index, made.path());
    }

    /**
     * nucleus accepts connections and answers nothing on them: apt goes on to the archive once it has given each of its
     * tries up.
     */
    @Test
    void mirrorsSkipSilentNucleus() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        final var made = built("p");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        suite.publish(upstream, key, made);
        final var client = mirrored(suite, AptClient.url(repository), ARCHIVE);
        // Shorter than apt's 30 seconds, with which the four tries of one file take over four minutes over http: there
        // apt 3.0.4 waits twice the timeout for each, and 7 seconds in all between them.
        client.httpTimeout(Duration.ofSeconds(3));
        assertSucceeded(client.update());

        final var install = nucleus.whilePaused(() -> client.install(made));

        assertInstalled(install, made);
        assertEquals(TRIES, failedTries(install, AptClient.url(repository)), install.output());
        assertAskedArchive(made.path());
        // nucleus serves again.
        assertInstalled(client(repository, suite), made);
    }

    /**
     * apt goes on to the archive at once when nucleus answers 403, and installs the package that nucleus denies. That
     * is what apt does, not what it should do: a deny rule does not hold for a client with such a list.
     */
    @Test
    void mirrorsGetDeniedPackage() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.PLAIN);
        // refusesDeniedPackage publishes another content at this path: each builds and publishes its own before use.
        final var denied = builder.build(Nucleus.APT_DENIED_PACKAGE, content());
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        suite.publish(upstream, key, denied);
        final var client = mirrored(suite, AptClient.url(repository), ARCHIVE);
        assertSucceeded(client.update());
        final var refused = Nucleus.request(repository, denied.path(), 403);
        final var before = nucleus.logLines(refused, 0);

        final var install = client.install(denied);

        assertInstalled(install, denied);
        assertEquals(1, failedTries(install, AptClient.url(repository)), install.output());
        assertEquals(before + 1, nucleus.logLines(refused, (int) before + 1), install.output());
        assertEquals(List.of(), nucleus.cachedPaths(repository, denied.name()));
        assertAskedArchive(denied.path());
    }

    /** nucleus cuts off the package with the wrong byte each time, and apt then gets the archive's copy. */
    @Test
    void mirrorsReplaceCutOffPackage() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.SPOILED);
        final var spoiled = built(UpstreamServer.SPOILED_PREFIX);
        final var good = built("t");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        suite.publish(upstream, key, spoiled, good);
        final var client = mirrored(suite, AptClient.url(repository), ARCHIVE);
        assertSucceeded(client.update());

        final var install = client.install(spoiled, good);

        assertInstalled(install, spoiled);
        assertInstalled(install, good);
        assertEquals(TRIES, failedTries(install, AptClient.url(repository)), install.output());
        nucleus.assertCutOff("apt", repository, spoiled.path(), spoiled.cachedPath(), WRONG_BYTE);
        assertEquals(TRIES, upstream.asked(Behaviour.SPOILED, spoiled.path()), install.output());
        assertEquals(1, upstream.asked(Behaviour.SPOILED, good.path()), install.output());
        assertAskedArchive(spoiled.path());
        assertFalse(upstream.requestsTo(Upstream.ELSEWHERE).contains(plainPath(good.path())), install.output());
    }

    /**
     * nucleus has an older {@code InRelease} than the archive, which it serves since its upstream answers no more. apt
     * takes it and does not ask the archive: a new client lacks the newer package, and one that has the newer lists
     * keeps them without a word.
     */
    @Test
    void mirrorsTakeOlderInRelease() throws IOException, InterruptedException, GeneralSecurityException {
        final var repository = Nucleus.apt(Behaviour.UNAVAILABLE);
        final var first = built("p");
        final var second = built("q");
        final var suite = new AptSuite(architecture, true, AptSuite.Index.XZ);
        suite.publish(upstream, key, first);
        assertInstalled(client(repository, suite), first);
        Thread.sleep(PAST_TTL);
        suite.publish(upstream, key, first, second);

        final var client = mirrored(suite, AptClient.url(repository), ARCHIVE);
        assertSucceeded(client.update());
        final var missing = client.install(second);
        assertEquals(100, missing.exitCode(), missing.output());
        assertTrue(missing.output().contains("Unable to locate package " + second.name()), missing.output());
        assertInstalled(client.install(first), first);
        assertFalse(upstream.requestsTo(Upstream.ELSEWHERE).contains(plainPath(suite.inRelease())));

        final var newer = mirrored(suite, ARCHIVE);
        assertSucceeded(newer.update());
        final var before = upstream.requestsTo(Upstream.ELSEWHERE);
        use(newer, suite, AptClient.url(repository), ARCHIVE);

        final var update = newer.update();
        final var install = newer.install(second);

        assertSucceeded(update);
        assertTrue(update.output().contains(AptClient.url(repository) + " " + suite.name() + " InRelease"),
                update.output());
        assertTrue(update.output().lines().noneMatch(line -> line.startsWith("W:") || line.startsWith("N:")),
                update.output());
        assertFalse(update.output().contains("Packages"), update.output());
        assertInstalled(install, second);
        assertEquals(before, upstream.requestsTo(Upstream.ELSEWHERE), update.output() + install.output());
        // No list that passed through nucleus names the package, so it is served unchecked.
        assertEquals(List.of(second.cachedPath() + "/unverified"), nucleus.cachedPaths(repository, second.name()));
    }

    /** A new client of the suite, through a list of mirrors. */
    private static AptClient mirrored(final AptSuite suite, final String... mirrors)
            throws IOException, InterruptedException, GeneralSecurityException {
        final var client = new AptClient(network);
        use(client, suite, mirrors);
        return client;
    }

    /** Gives the client this list of mirrors, in place of one that it had. */
    private static void use(final AptClient client, final AptSuite suite, final String... mirrors)
            throws GeneralSecurityException {
        client.useMirrors(suite.name(), key.certificate(), upstream.certificate(), mirrors);
    }

    /** How often apt gave up a download from this mirror, by the lines that it prints for that. */
    private static long failedTries(final Execution execution, final String mirror) {
        return execution.output().lines().filter(line -> line.startsWith("Ign:") && line.contains(mirror + " "))
                .count();
    }

    /** Returns the path under which the upstream, or the archive that it stands in for, is asked for a good file. */
    private static String plainPath(final String path) {
        return "/" + Behaviour.PLAIN.segment() + "/" + path;
    }

    /** The upstream was asked for the index once, and not in the other way, by its hash or by its name. */
    private static void assertOnlyAskedFor(final AptSuite suite, final String index) {
        assertEquals(List.of(plainPath(index)),
                upstream.requests().stream().filter(line -> line.contains(suite.directory()))
                        .map(line -> line.substring(line.indexOf(' ') + 1)).toList());
    }

    private static void assertAskedArchive(final String... paths) {
        final var asked = upstream.requestsTo(Upstream.ELSEWHERE);
        for (final var path : paths) {
            assertTrue(asked.contains(plainPath(path)), path + " in " + asked);
        }
    }

    /** A new client of the suite. */
    private static AptClient client(final String repository, final AptSuite suite)
            throws IOException, InterruptedException, GeneralSecurityException {
        final var client = new AptClient(network);
        client.use(repository, suite.name(), key.certificate());
        return client;
    }

    /** A new package whose name starts with this. */
    private static AptPackage built(final String prefix) throws IOException, InterruptedException {
        return builder.build(prefix + UUID.randomUUID().toString().replace("-", ""), content());
    }

    private static byte[] content() {
        final var content = new byte[CONTENT];
        new Random().nextBytes(content);
        return content;
    }

    /** nucleus has one entry for the package: the one under the key of content that it checked. */
    private static void assertOnlyChecked(final String repository, final AptPackage made)
            throws IOException, InterruptedException {
        assertEquals(List.of(made.cachedPath()), nucleus.cachedPaths(repository, made.name()));
    }

    private static void assertSucceeded(final Execution execution) {
        assertEquals(0, execution.exitCode(), execution.output());
    }

    /** Updates the client's lists and installs the package. */
    private static void assertInstalled(final AptClient client, final AptPackage made)
            throws IOException, InterruptedException {
        assertSucceeded(client.update());
        assertInstalled(client.install(made), made);
    }

    private static void assertInstalled(final Execution install, final AptPackage made)
            throws IOException, InterruptedException {
        assertSucceeded(install);
        assertEquals(Optional.of(made.contentSha256()), install.sha256(made.installedFile()), install.output());
    }
}
