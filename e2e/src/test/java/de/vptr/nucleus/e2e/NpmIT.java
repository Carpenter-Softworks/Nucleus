package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Real npm and real pnpm against nucleus, with packages that the tests generate. */
class NpmIT {

    private static final String REPOSITORY = Nucleus.npm(Behaviour.PLAIN);

    private static Upstream upstream;
    private static Nucleus nucleus;
    private static NpmClient npm;
    private static NpmClient pnpm;

    @BeforeAll
    static void start() throws IOException, InterruptedException {
        // As in MavenIT, Ryuk removes the containers and the network.
        final var network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        final var registry = new Registry(network);
        npm = new NpmClient(network, "npm", registry);
        pnpm = new NpmClient(network, "pnpm", registry);
    }

    /** npm comes first and pnpm second, so that pnpm gets what nucleus stored for npm. */
    @Test
    void installsWithBothClients() throws IOException, InterruptedException {
        final var packages =
                List.of(published(NpmPackage.unscoped(Behaviour.PLAIN)), published(NpmPackage.scoped(Behaviour.PLAIN)));

        final var first = npm.install(REPOSITORY, packages);
        assertInstalled(first, packages);
        final var lockfile = first.read("package-lock.json");
        for (final var installed : packages) {
            final var resolved = "\"resolved\": \"https://" + Registry.ADDRESS + "/" + REPOSITORY + "/"
                    + installed.tarballPath() + "\"";
            assertTrue(lockfile.contains(resolved), "npm: " + resolved + "\n" + lockfile);
        }
        // npm's download has its line in the access log, so pnpm's has to add another.
        for (final var installed : packages) {
            assertEquals(1, downloads(installed, 1), "npm: " + installed.name());
        }

        final var second = pnpm.install(REPOSITORY, packages);
        assertInstalled(second, packages);
        final var pnpmLockfile = second.read("pnpm-lock.yaml");
        for (final var installed : packages) {
            assertTrue(pnpmLockfile.contains(installed.integrity()), "pnpm: " + installed.name() + "\n" + pnpmLockfile);
            assertEquals(2, downloads(installed, 2), "pnpm: " + installed.name());
            assertEquals(1, upstream.asked(Behaviour.PLAIN, installed.tarballPath()),
                    "npm, then pnpm: " + installed.name());
        }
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
     * Returns how many downloads of the tarball nucleus's access log shows with a 200, once it shows as many as
     * expected, or after five seconds.
     */
    private static long downloads(final NpmPackage installed, final int expected) throws InterruptedException {
        final var request = "\"GET /" + REPOSITORY + "/" + installed.tarballPath() + " HTTP/1.1\" 200 ";
        return nucleus.logLines(request, expected);
    }
}
