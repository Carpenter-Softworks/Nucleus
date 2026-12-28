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

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.Network;

/**
 * Real apt against nucleus, with packages and signed suites that the tests generate. Each test has a suite and packages
 * of its own, and each client is a new container. An index is packed with XZ alone unless a test says otherwise.
 */
class AptIT {

    private static final int CONTENT = 128 * 1024;

    /** What apt prints when nucleus cuts off a response that it reads. */
    private static final String APT_CUT_OFF = "Error reading from server. Remote end closed connection";

    /** Longer than the {@code ttl} of the apt repositories, so that nucleus asks for an {@code InRelease} again. */
    private static final Duration PAST_TTL = Duration.ofMillis(5500);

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
                "ADR-32 and ADR-38 in docs/decisions.md name apt's version: change them with the image");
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
        assertEquals(1, upstream.asked(Behaviour.PLAIN, index));
        assertEquals(1, upstream.asked(Behaviour.PLAIN, made.path()));
        // The other way to ask for the index was not taken.
        assertEquals(List.of("/" + Behaviour.PLAIN.segment() + "/" + index),
                upstream.requests().stream().filter(line -> line.contains(suite.directory()))
                        .map(line -> line.substring(line.indexOf(' ') + 1)).toList());
        assertOnlyChecked(repository, made);

        Thread.sleep(PAST_TTL);
        final var before = upstream.requests().size();
        assertInstalled(client(repository, suite), made);
        final var after = upstream.requests();
        assertEquals(
                List.of("upstream:" + UpstreamServer.PORT + " /" + Behaviour.PLAIN.segment() + "/" + suite.inRelease()),
                after.subList(before, after.size()));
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
        nucleus.assertCutOff("apt", repository, spoiled.path(), spoiled.cachedPath(),
                "Security event, no content: UntrustedContentException");
        // apt tries three times more, and nucleus asks the upstream again each time.
        assertEquals(4, upstream.asked(Behaviour.SPOILED, spoiled.path()), install.output());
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
        assertEquals(2, nucleus.logLines(Nucleus.request(repository, made.path()) + "200 ", 2));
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
        final var patches = Nucleus.request(repository, indexes.get(1)) + "404 ";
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

        final var refused = Nucleus.request(repository, indexes.get(0)) + "404 ";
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

        final var missing = Nucleus.request(repository, index) + "404 ";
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

        final var install = client.install(denied);

        assertEquals(100, install.exitCode(), install.output());
        assertTrue(install.output().contains("403  Forbidden"), install.output());
        assertEquals(Optional.empty(), install.sha256(denied.installedFile()), install.output());
        final var refused = Nucleus.request(repository, denied.path()) + "403 ";
        assertTrue(nucleus.logWith(refused).contains(refused), install.output());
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
