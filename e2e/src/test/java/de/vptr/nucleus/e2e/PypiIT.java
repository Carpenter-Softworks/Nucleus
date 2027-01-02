package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.Network;

/** Real pip and real uv against nucleus, with projects that the tests generate. */
class PypiIT {

    private static final String REPOSITORY = Format.PYPI.repository(Behaviour.PLAIN);

    /** What pip prints when nucleus cuts off a response that it reads. */
    private static final String PIP_CUT_OFF = "Connection interrupted while downloading";

    /** What uv prints when nucleus cuts off a response that it reads. */
    private static final String UV_CUT_OFF = "end of file before message length reached";

    /** What pip prints when a file does not have the digest that the page names. */
    private static final String PIP_WRONG_DIGEST = "DO NOT MATCH THE HASHES";

    /** What uv prints when a file does not have the digest that the page names. */
    private static final String UV_WRONG_DIGEST = "Hash mismatch for ";

    /** What uv prints when a link of a proxy index's page does not lie below its {@code artifact-base-url}. */
    private static final String UV_WRONG_PREFIX = "does not match the `artifact-base-url` prefix";

    /** The clients by their name. */
    private static final Map<String, PypiClient> CLIENTS = new LinkedHashMap<>();

    private static Network network;
    private static Upstream upstream;
    private static Nucleus nucleus;
    private static Registry registry;

    @BeforeAll
    static void start() throws IOException, InterruptedException {
        // As in MavenIT, Ryuk removes the containers and the network.
        network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        registry = new Registry(network);
        clients().forEach(
                name -> CLIENTS.put(name, new PypiClient(network, name, Registry.ADDRESS, registry.certificate())));
    }

    static List<String> clients() {
        return List.of(PypiClient.PIP, PypiClient.UV);
    }

    /**
     * pip comes first and uv second, so that uv gets the files that nucleus stored for pip. Only the metadata of the
     * requested project names the other.
     */
    @Test
    void installsWithBothClients() throws IOException, InterruptedException {
        final var dependency = published(PypiPackage.of(Behaviour.PLAIN));
        final var requested = published(PypiPackage.depending(Behaviour.PLAIN, dependency));
        final var projects = List.of(requested, dependency);

        final var first = client(PypiClient.PIP).install(REPOSITORY, requested, Optional.empty());
        assertInstalled(first, projects);
        final var report = first.read(PypiClient.REPORT);
        for (final var installed : projects) {
            assertTrue(report.contains("\"url\": \"" + link(installed) + "\""), report);
            assertTrue(report.contains("\"sha256\": \"" + installed.wheelSha256() + "\""), report);
            // The metadata and the wheel are looked up in the page that was read for pip.
            assertEquals(1, upstream.asked(Behaviour.PLAIN, installed.pagePath()), first.output());
            // pip's downloads have their lines in the access log, so uv's have to add others.
            assertDownloads(REPOSITORY, installed, 1, first);
        }

        final var second = client(PypiClient.UV).install(REPOSITORY, requested, Optional.empty());
        assertInstalled(second, projects);
        final var lockfile = second.read("uv.lock");
        for (final var installed : projects) {
            final var wheel = "url = \"" + link(installed) + "\", hash = \"sha256:" + installed.wheelSha256() + "\"";
            assertTrue(lockfile.contains(wheel), lockfile);
            assertDownloads(REPOSITORY, installed, 2, second);
            assertEquals(1, upstream.asked(Behaviour.PLAIN, installed.wheelPath()), second.output());
            assertEquals(1, upstream.asked(Behaviour.PLAIN, installed.metadataPath()), second.output());
        }
    }

    /**
     * uv installs through nucleus as a proxy index, and writes the lockfile that it writes without nucleus. That
     * lockfile then installs without it.
     */
    @Test
    void locksThroughProxyIndexWhatWorksWithoutNucleus() throws IOException, InterruptedException {
        final var dependency = published(PypiPackage.inPackages(Optional.empty()));
        final var requested = published(PypiPackage.inPackages(Optional.of(dependency)));
        final var projects = List.of(requested, dependency);
        final var uv = proxiedUv();

        final var through =
                uv.sync(requested, Optional.of(Nucleus.PYPI_PROXIED), Optional.of(nucleus.token()), Optional.empty());

        assertInstalled(through, projects);
        for (final var installed : projects) {
            final var file = atIndex(installed);
            assertDownloads(Nucleus.PYPI_PROXIED, file, file + ".metadata", 1, through);
            assertEquals(1, upstream.asked(Behaviour.PLAIN, installed.upstreamWheelPath()), through.output());
        }

        final var direct = uv.sync(requested, Optional.empty(), Optional.empty(), Optional.empty());

        assertInstalled(direct, projects);
        final var lockfile = through.read("uv.lock");
        assertEquals(direct.read("uv.lock"), lockfile, through.output());
        assertFalse(lockfile.contains(Registry.ADDRESS), lockfile);
        nucleus.assertWithoutToken(PypiClient.UV, lockfile);

        final var frozen = uv.sync(requested, Optional.empty(), Optional.empty(), Optional.of(lockfile));

        assertInstalled(frozen, projects);
        // Once each by nucleus, by uv without it and by uv with the lockfile. nucleus has the file stored by then, so a
        // request through it would leave the count at two.
        for (final var installed : projects) {
            assertEquals(3, upstream.asked(Behaviour.PLAIN, installed.upstreamWheelPath()), frozen.output());
        }
    }

    /**
     * A lockfile that was written at the upstream installs through nucleus, and without the token not at all: uv does
     * not go to the upstream instead.
     */
    @Test
    void installsLockfileOfUpstreamThroughProxyIndex() throws IOException, InterruptedException {
        final var dependency = published(PypiPackage.inPackages(Optional.empty()));
        final var requested = published(PypiPackage.inPackages(Optional.of(dependency)));
        final var projects = List.of(requested, dependency);
        final var uv = proxiedUv();
        final var direct = uv.sync(requested, Optional.empty(), Optional.empty(), Optional.empty());
        assertInstalled(direct, projects);
        final var lockfile = Optional.of(direct.read("uv.lock"));

        final var through =
                uv.sync(requested, Optional.of(Nucleus.PYPI_PROXIED), Optional.of(nucleus.token()), lockfile);

        assertInstalled(through, projects);
        for (final var installed : projects) {
            final var file = atIndex(installed);
            assertEquals(1, downloads(Nucleus.PYPI_PROXIED, file, 1), through.output());
        }

        final var asked =
                projects.stream().map(one -> upstream.asked(Behaviour.PLAIN, one.upstreamWheelPath())).toList();
        final var refused = uv.sync(requested, Optional.of(Nucleus.PYPI_PROXIED), Optional.empty(), lockfile);

        assertTrue(refused.failed(), refused.output());
        assertTrue(refused.output().contains("401 Unauthorized"), refused.output());
        for (final var installed : projects) {
            assertEquals(Optional.empty(), refused.sha256(uv.pathOf(installed.installedMember())), refused.output());
        }
        assertEquals(asked,
                projects.stream().map(one -> upstream.asked(Behaviour.PLAIN, one.upstreamWheelPath())).toList(),
                refused.output());
    }

    /**
     * uv refuses a link of the page that does not lie below the proxy's {@code artifact-base-url}, as ADR-34 assumes,
     * and writes no lockfile. Without the proxy the same project locks and installs.
     */
    @Test
    void refusesLinkOutsideArtifactBaseUrl() throws IOException, InterruptedException {
        final var made = published(PypiPackage.of(Behaviour.PLAIN));
        final var uv = proxiedUv();

        final var through =
                uv.sync(made, Optional.of(Nucleus.PYPI_PROXIED), Optional.of(nucleus.token()), Optional.empty());
        final var direct = uv.sync(made, Optional.empty(), Optional.empty(), Optional.empty());

        assertTrue(through.failed(), through.output());
        assertTrue(through.output().contains(UV_WRONG_PREFIX), through.output());
        assertEquals(Optional.empty(), through.sha256("uv.lock"), through.output());
        assertInstalled(direct, List.of(made));
        assertTrue(direct.sha256("uv.lock").isPresent(), direct.output());
    }

    @ParameterizedTest
    @MethodSource("clients")
    void cutsOffWrongByte(final String client) throws IOException, InterruptedException {
        assertCutOff(client, Behaviour.CORRUPT, false);
    }

    @ParameterizedTest
    @MethodSource("clients")
    void cutsOffWrongByteOfMetadata(final String client) throws IOException, InterruptedException {
        assertCutOff(client, Behaviour.CORRUPT, true);
    }

    @ParameterizedTest
    @MethodSource("clients")
    void cutsOffWhatTheUpstreamCutsShort(final String client) throws IOException, InterruptedException {
        assertCutOff(client, Behaviour.TRUNCATED, false);
    }

    @ParameterizedTest
    @MethodSource("clients")
    void cutsOffMetadataThatTheUpstreamCutsShort(final String client) throws IOException, InterruptedException {
        assertCutOff(client, Behaviour.TRUNCATED, true);
    }

    /**
     * Each client checks the digests of the page itself, as ADR-34 assumes. nucleus lets no whole file with a wrong
     * byte through, so the client asks the upstream here. The files are whole and valid, and the page names a wrong
     * digest for one of them: a damaged wheel would fail as an archive before uv compares its digest.
     */
    @ParameterizedTest
    @MethodSource("clients")
    void clientChecksDigestsItself(final String client) throws IOException, InterruptedException {
        final var direct = new PypiClient(network, client, "upstream:" + UpstreamServer.PORT, upstream.certificate());
        for (final var ofMetadata : List.of(false, true)) {
            final var made = PypiPackage.of(Behaviour.PLAIN);
            made.filesWithWrongDigest(ofMetadata).forEach(upstream::publish);

            final var install = direct.install(Behaviour.PLAIN.segment(), made, Optional.empty());

            assertEquals(1, install.exitCode(), install.output());
            assertTrue(install.output().contains(PypiClient.PIP.equals(client) ? PIP_WRONG_DIGEST : UV_WRONG_DIGEST),
                    install.output());
            assertEquals(Optional.empty(), install.sha256(direct.pathOf(made.installedMember())), install.output());
        }
    }

    /**
     * Each client may retry once, and both get the wheel within the one install: pip resumes the download, to which
     * nucleus answers with the whole file, and uv asks again without a word.
     */
    @ParameterizedTest
    @MethodSource("clients")
    void downloadsAgainAfterInterruption(final String client) throws IOException, InterruptedException {
        final var repository = Format.PYPI.repository(Behaviour.INTERRUPTED);
        final var made = published(PypiPackage.of(Behaviour.INTERRUPTED));

        final var install = client(client).install(repository, made, Optional.empty());

        assertInstalled(install, List.of(made));
        if (PypiClient.PIP.equals(client)) {
            assertTrue(install.output().contains(PIP_CUT_OFF), install.output());
        }
        // Both answers began with a 200, so the client met a cut-off and no refusal, and got the whole file after it.
        assertEquals(2, downloads(repository, made.wheelPath(), 2), install.output());
        // Once cut off and once whole: nucleus kept nothing of the first.
        assertEquals(2, upstream.asked(Behaviour.INTERRUPTED, made.wheelPath()), install.output());
    }

    @Test
    void followsRedirectToAnotherHost() throws IOException, InterruptedException {
        final var made = published(PypiPackage.of(Behaviour.MOVED));

        final var install =
                client(PypiClient.PIP).install(Format.PYPI.repository(Behaviour.MOVED), made, Optional.empty());

        assertInstalled(install, List.of(made));
        assertEquals(1, upstream.asked(Behaviour.MOVED, made.wheelPath()), install.output());
        assertEquals(1, upstream.asked(Behaviour.MOVED, made.metadataPath()), install.output());
        final var requests = upstream.requests();
        for (final var path : List.of(made.pagePath(), made.wheelPath(), made.metadataPath())) {
            final var redirected = "files:" + UpstreamServer.PORT + " /" + Behaviour.PLAIN.segment() + "/" + path;
            assertTrue(requests.contains(redirected), redirected);
        }
    }

    @ParameterizedTest
    @MethodSource("clients")
    void readsRestrictedRepositoryWithTokenOnly(final String client) throws IOException, InterruptedException {
        final var made = published(PypiPackage.of(Behaviour.PLAIN));

        final var allowed = client(client).install(Format.PYPI.restricted(), made, Optional.of(nucleus.token()));
        final var refused = client(client).install(Format.PYPI.restricted(), made, Optional.empty());

        nucleus.assertWithoutToken(client, allowed.output());
        assertInstalled(allowed, List.of(made));
        if (PypiClient.UV.equals(client)) {
            nucleus.assertWithoutToken(client, allowed.read("uv.lock"));
        }
        assertEquals(1, refused.exitCode(), refused.output());
        final var unauthorized = PypiClient.PIP.equals(client) ? "401 Client Error: Unauthorized" : "401 Unauthorized";
        assertTrue(refused.output().contains(unauthorized), refused.output());
        nucleus.assertHidesToken(client, Format.PYPI.restricted(), made.wheelPath());
    }

    private static PypiClient client(final String name) {
        return Objects.requireNonNull(CLIENTS.get(name), name);
    }

    /** uv that reaches nucleus and the upstream, and trusts the certificates of both. */
    private static PypiClient proxiedUv() throws IOException, InterruptedException {
        return new PypiClient(network, PypiClient.UV, Registry.ADDRESS,
                registry.certificate() + upstream.certificate());
    }

    /**
     * Returns where a repository answers a wheel by its path below {@link PypiPackage#ARTIFACT_BASE_URL}, as a proxy
     * index of uv asks for it.
     */
    private static String atIndex(final PypiPackage installed) {
        return "-/files/" + installed.artifactPath();
    }

    private static String cutOff(final String client) {
        return PypiClient.PIP.equals(client) ? PIP_CUT_OFF : UV_CUT_OFF;
    }

    private static String link(final PypiPackage installed) {
        return "https://" + Registry.ADDRESS + "/" + REPOSITORY + "/" + installed.wheelPath();
    }

    private static PypiPackage published(final PypiPackage made) {
        made.files().forEach(upstream::publish);
        return made;
    }

    /**
     * An install fails because nucleus cut off a response that it had begun with 200, and does not install the random
     * content. The exit code is the client's own, not that of the time limit. The response is the wheel, or, with a
     * large metadata file, that file, and then the client never asks for the wheel. Allowed one retry, pip asks twice
     * for either, and uv twice for the metadata file. uv asks four times for the wheel: it first unpacks it while it
     * arrives and then downloads it to disk, with one retry each.
     */
    private static void assertCutOff(final String client, final Behaviour behaviour, final boolean metadata)
            throws IOException, InterruptedException {
        final var made = published(metadata ? PypiPackage.withLargeMetadata(behaviour) : PypiPackage.of(behaviour));
        final var repository = Format.PYPI.repository(behaviour);
        final var file = metadata ? made.metadataPath() : made.wheelPath();
        final var pip = PypiClient.PIP.equals(client);

        final var install = client(client).install(repository, made, Optional.empty());

        assertEquals(pip ? 1 : 2, install.exitCode(), install.output());
        assertTrue(install.output().contains(cutOff(client)), install.output());
        assertEquals(Optional.empty(), install.sha256(client(client).pathOf(made.installedMember())), install.output());
        nucleus.assertCutOff(client, Format.PYPI, behaviour, file, metadata ? made.cachedMetadataPath() : file);
        final var requests = pip || metadata ? 2 : 4;
        assertEquals(requests, downloads(repository, file, requests), install.output());
        if (metadata) {
            assertEquals(0, upstream.asked(behaviour, made.wheelPath()), install.output());
        }
    }

    private static void assertInstalled(final Execution install, final List<PypiPackage> projects)
            throws IOException, InterruptedException {
        assertEquals(0, install.exitCode(), install.output());
        for (final var installed : projects) {
            assertEquals(Optional.of(installed.memberSha256()),
                    install.sha256(client(install.client()).pathOf(installed.installedMember())), install.output());
        }
    }

    /** nucleus's access log shows as many downloads of the wheel and of its metadata file, each with a 200. */
    private static void assertDownloads(final String repository, final PypiPackage installed, final int expected,
            final Execution install) throws InterruptedException {
        assertDownloads(repository, installed.wheelPath(), installed.metadataPath(), expected, install);
    }

    private static void assertDownloads(final String repository, final String wheel, final String metadata,
            final int expected, final Execution install) throws InterruptedException {
        assertEquals(expected, downloads(repository, wheel, expected), install.output());
        assertEquals(expected, downloads(repository, metadata, expected), install.output());
    }

    private static long downloads(final String repository, final String file, final int expected)
            throws InterruptedException {
        return nucleus.logLines(Nucleus.request(repository, file, 200), expected);
    }
}
