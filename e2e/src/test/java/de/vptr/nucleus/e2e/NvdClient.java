package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * OWASP dependency-check, in a container that stays up. Each {@link #update} starts with a data directory of its own.
 * It only reads NVD's data feeds: what it would fetch from the internet besides them is switched off.
 */
final class NvdClient {

    /** Where the test classes are, for {@link CveList}. */
    private static final String CLASSES = "/opt/e2e";

    /** The mode of the copied classes, rwxr-xr-x: the image's user is not the one whose umask made them. */
    private static final int FOR_EVERYONE = 0b111_101_101;

    private final GenericContainer<?> container;

    NvdClient(final Network network) {
        this.container =
                new GenericContainer<>(DockerImageName.parse(Images.of("dependency-check"))).withNetwork(network)
                        .withCopyToContainer(MountableFile.forHostPath("target/test-classes", FOR_EVERYONE), CLASSES)
                        .withCreateContainerCmdModifier(command -> command.withEntrypoint("sleep", "infinity"));
        this.container.start();
    }

    /**
     * Updates an empty database from the feeds of nucleus's repository. The environment is the update's own: a token
     * goes there, as {@code NUCLEUS_TOKEN}, and into no file. The shell puts it on dependency-check's command line,
     * which the host can read too: it is made for this run and opens only this nucleus.
     */
    Update update(final String repository, final Map<String, String> environment)
            throws IOException, InterruptedException {
        final var directory = "/tmp/" + UUID.randomUUID();
        final var login = environment.containsKey("NUCLEUS_TOKEN")
                ? " --nvdUser " + Nucleus.USER + " --nvdPassword \"$NUCLEUS_TOKEN\"" : "";
        // The script has no value from outside the tests; the two arguments are passed beside it.
        final var script = "exec timeout 120 /usr/share/dependency-check/bin/dependency-check.sh --updateonly"
                + " --disableVersionCheck --disableHostedSuppressions --disableKnownExploited --disableRetireJs"
                + " --data \"$1\" --nvdDatafeed \"$2\"" + login;
        final var command = new String[] { "sh", "-c", script, "sh", directory,
                "http://nucleus:8080/" + repository + "/nvdcve-2.0-{0}.json.gz" };
        return Update.run(this.container, ExecConfig.builder().command(command).envVars(environment).build(),
                directory);
    }

    /** A finished update: dependency-check's exit code and output, and its data directory. */
    record Update(GenericContainer<?> container, ExecConfig command, String directory, int exitCode, String output) {

        private static Update run(final GenericContainer<?> container, final ExecConfig command, final String directory)
                throws IOException, InterruptedException {
            final var result = container.execInContainer(command);
            return new Update(container, command, directory, result.getExitCode(),
                    result.getStdout() + result.getStderr());
        }

        /** Runs the same update once more, on the same data directory. */
        Update again() throws IOException, InterruptedException {
            return run(this.container, this.command, this.directory);
        }

        /** Returns the IDs of the CVEs in the database, read by {@link CveList}. */
        Set<String> cves() throws IOException, InterruptedException {
            final var list = this.directory + "/cves.txt";
            // The user and the password are dependency-check's own defaults for its local database.
            final var result = this.container.execInContainer("/opt/jdk/bin/java", "-cp",
                    "/usr/share/dependency-check/lib/*:" + CLASSES, CveList.class.getName(),
                    "jdbc:h2:file:" + this.directory + "/odc;IFEXISTS=TRUE;ACCESS_MODE_DATA=r", "dcuser",
                    "DC-Pass1337!", list);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException(result.getStdout() + result.getStderr());
            }
            return this.container.copyFileFromContainer(list,
                    in -> new String(in.readAllBytes(), StandardCharsets.US_ASCII).lines().collect(Collectors.toSet()));
        }
    }
}
