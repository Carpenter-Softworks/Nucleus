package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Real npm and real pnpm against nucleus, with packages that the tests generate. */
class NpmIT {

    private static final String NPM = "npm";

    private static final String PNPM = "pnpm";

    private static final String REPOSITORY = Nucleus.npm(Behaviour.PLAIN);

    /** What npm prints when nucleus cuts off a response that it reads. */
    private static final String NPM_CUT_OFF = "network aborted";

    /** What pnpm prints when nucleus cuts off a response that it reads. */
    private static final String PNPM_CUT_OFF = "end of file before message length reached";

    /** The clients by the service of their image. */
    private static final Map<String, NpmClient> CLIENTS = new LinkedHashMap<>();

    private static Upstream upstream;
    private static Nucleus nucleus;

    @BeforeAll
    static void start() throws IOException, InterruptedException {
        // As in MavenIT, Ryuk removes the containers and the network.
        final var network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        final var registry = new Registry(network);
        for (final var service : clients()) {
            CLIENTS.put(service, new NpmClient(network, service, registry));
        }
    }

    static List<String> clients() {
        return List.of(NPM, PNPM);
    }

    /** npm comes first and pnpm second, so that pnpm gets what nucleus stored for npm. */
    @Test
    void installsWithBothClients() throws IOException, InterruptedException {
        final var packages =
                List.of(published(NpmPackage.unscoped(Behaviour.PLAIN)), published(NpmPackage.scoped(Behaviour.PLAIN)));

        final var first = client(NPM).install(REPOSITORY, packages, Map.of());
        assertInstalled(first, packages);
        final var lockfile = first.read("package-lock.json");
        for (final var installed : packages) {
            final var resolved = "\"resolved\": \"https://" + Registry.ADDRESS + "/" + REPOSITORY + "/"
                    + installed.tarballPath() + "\"";
            assertTrue(lockfile.contains(resolved), "npm: " + resolved + "\n" + lockfile);
        }
        // npm's download has its line in the access log, so pnpm's has to add another.
        for (final var installed : packages) {
            assertEquals(1, downloads(REPOSITORY, installed, 1), "npm: " + installed.name());
        }

        final var second = client(PNPM).install(REPOSITORY, packages, Map.of());
        assertInstalled(second, packages);
        final var pnpmLockfile = second.read("pnpm-lock.yaml");
        for (final var installed : packages) {
            assertTrue(pnpmLockfile.contains(installed.integrity()), "pnpm: " + installed.name() + "\n" + pnpmLockfile);
            assertEquals(2, downloads(REPOSITORY, installed, 2), "pnpm: " + installed.name());
            assertEquals(1, upstream.asked(Behaviour.PLAIN, installed.tarballPath()),
                    "npm, then pnpm: " + installed.name());
        }
    }

    @ParameterizedTest
    @MethodSource("clients")
    void cutsOffWrongByte(final String client) throws IOException, InterruptedException {
        assertCutOff(client, Behaviour.CORRUPT, "Security event, no content: UntrustedContentException");
    }

    @ParameterizedTest
    @MethodSource("clients")
    void cutsOffWhatTheUpstreamCutsShort(final String client) throws IOException, InterruptedException {
        assertCutOff(client, Behaviour.TRUNCATED, "No content: BrokenBodyException");
    }

    /**
     * pnpm's own retry gets the tarball within the one install. npm does not retry a download that broke off, so its
     * first install fails and a second one of the same project succeeds.
     */
    @ParameterizedTest
    @MethodSource("clients")
    void downloadsAgainAfterInterruption(final String client) throws IOException, InterruptedException {
        final var made = published(NpmPackage.unscoped(Behaviour.INTERRUPTED));

        var last = client(client).install(Nucleus.npm(Behaviour.INTERRUPTED), List.of(made), Map.of());
        assertTrue(last.output().contains(cutOff(client)), last.output());
        if (NPM.equals(client)) {
            assertNotEquals(0, last.exitCode(), last.output());
            last = last.again();
        }

        assertInstalled(last, List.of(made));
        // Once cut off and once whole: nucleus kept nothing of the first.
        assertEquals(2, upstream.asked(Behaviour.INTERRUPTED, made.tarballPath()), client);
    }

    @Test
    void followsRedirectToAnotherHost() throws IOException, InterruptedException {
        // Scoped, so that the redirected request for the document has the escaped slash in it.
        final var made = published(NpmPackage.scoped(Behaviour.MOVED));

        final var install = client(NPM).install(Nucleus.npm(Behaviour.MOVED), List.of(made), Map.of());

        assertInstalled(install, List.of(made));
        final var requests = upstream.requests();
        for (final var path : List.of(made.name().replace("/", "%2f"), made.tarballPath())) {
            assertEquals(1, upstream.asked(Behaviour.MOVED, path), install.output());
            final var redirected = "files:" + UpstreamServer.PORT + " /" + Behaviour.PLAIN.segment() + "/" + path;
            assertTrue(requests.contains(redirected), redirected);
        }
    }

    @ParameterizedTest
    @MethodSource("clients")
    void readsRestrictedRepositoryWithTokenOnly(final String client) throws IOException, InterruptedException {
        final var made = published(NpmPackage.unscoped(Behaviour.PLAIN));
        final var token = nucleus.token();
        final var password = Base64.getEncoder().encodeToString(token.getBytes(StandardCharsets.US_ASCII));

        final var allowed = client(client).install(Nucleus.NPM_RESTRICTED, List.of(made),
                Map.of(NpmClient.PASSWORD_VARIABLE, password));
        final var refused = client(client).install(Nucleus.NPM_RESTRICTED, List.of(made), Map.of());

        assertFalse(allowed.output().contains(token), client + ": the token was found");
        assertFalse(allowed.output().contains(password), client + ": the token in Base64 was found");
        assertInstalled(allowed, List.of(made));
        assertNotEquals(0, refused.exitCode(), refused.output());
        assertTrue(refused.output().contains(NPM.equals(client) ? "npm error code E401" : "ERR_PNPM_FETCH_401"),
                refused.output());
        nucleus.assertHidesToken(client, Nucleus.NPM_RESTRICTED + "/" + made.tarballPath());
    }

    private static NpmClient client(final String service) {
        return Objects.requireNonNull(CLIENTS.get(service), service);
    }

    private static String cutOff(final String client) {
        return NPM.equals(client) ? NPM_CUT_OFF : PNPM_CUT_OFF;
    }

    private static NpmPackage published(final NpmPackage made) {
        made.files().forEach(upstream::publish);
        return made;
    }

    private static void assertInstalled(final NpmClient.Install install, final List<NpmPackage> packages)
            throws IOException, InterruptedException {
        assertEquals(0, install.exitCode(), install.output());
        for (final var installed : packages) {
            assertEquals(Optional.of(installed.memberSha256()), install.sha256(installed, NpmPackage.MEMBER),
                    install.output());
        }
    }

    /**
     * An install fails because nucleus cut off a response that it had begun with 200, and leaves nothing of the
     * package. npm asks for the tarball once, and pnpm once more for its one retry. The event is how nucleus's line
     * about the tarball starts.
     */
    private static void assertCutOff(final String client, final Behaviour behaviour, final String event)
            throws IOException, InterruptedException {
        final var made = published(NpmPackage.unscoped(behaviour));
        final var repository = Nucleus.npm(behaviour);

        final var install = client(client).install(repository, List.of(made), Map.of());

        assertNotEquals(0, install.exitCode(), install.output());
        assertTrue(install.output().contains(cutOff(client)), install.output());
        assertEquals(Optional.empty(), install.sha256(made, NpmPackage.MEMBER), install.output());
        nucleus.assertCutOff(client, repository, made.tarballPath(), made.cachedPath(), event);
        final var requests = NPM.equals(client) ? 1 : 2;
        assertEquals(requests, downloads(repository, made, requests), install.output());
    }

    /**
     * Returns how many downloads of the tarball nucleus's access log shows with a 200, once it shows as many as
     * expected, or after five seconds.
     */
    private static long downloads(final String repository, final NpmPackage installed, final int expected)
            throws InterruptedException {
        final var request = "\"GET /" + repository + "/" + installed.tarballPath() + " HTTP/1.1\" 200 ";
        return nucleus.logLines(request, expected);
    }
}
