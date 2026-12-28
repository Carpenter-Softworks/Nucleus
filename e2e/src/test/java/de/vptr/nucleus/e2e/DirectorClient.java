package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * The p2 director, in a container that stays up. Each run has a copy of the director, a home directory and a
 * destination of its own, and so no cache that another run filled. It trusts the certificates of {@link Registry},
 * through which it reaches nucleus, and of {@link Upstream}, which the tests also ask directly.
 */
final class DirectorClient {

    private static final String REGISTRY_CERTIFICATE = "/etc/registry.pem";

    private static final String UPSTREAM_CERTIFICATE = "/etc/upstream.pem";

    static final String TRUST_STORE = "/etc/trust.p12";

    /** Where a run installs to, below its directory. */
    private static final String DESTINATION = "destination";

    private final GenericContainer<?> container;
    /** Not a secret: the store holds two certificates of this run. */
    private final String password = UUID.randomUUID().toString();

    DirectorClient(final Network network, final Registry registry, final Upstream upstream)
            throws IOException, InterruptedException {
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of("p2-director"))).withNetwork(network)
                .withCopyToContainer(Transferable.of(registry.certificate()), REGISTRY_CERTIFICATE)
                .withCopyToContainer(Transferable.of(upstream.certificate()), UPSTREAM_CERTIFICATE)
                .withCommand("sleep", "infinity");
        Containers.start(this.container);
        trust(this.container, this.password, "registry", REGISTRY_CERTIFICATE);
        trust(this.container, this.password, "upstream", UPSTREAM_CERTIFICATE);
    }

    /** Returns where an installation has a bundle, below the directory of its run. */
    static String installed(final String fileName) {
        return DESTINATION + "/plugins/" + fileName;
    }

    /** Lists the units of the repository at this URL. */
    Execution list(final String url) throws IOException, InterruptedException {
        return this.run(directory(), Map.of(), url, "-list");
    }

    /** Installs a unit of the repository at this URL into a new destination. */
    Execution install(final String url, final String unit) throws IOException, InterruptedException {
        return this.installWith(Map.of(), url, unit);
    }

    /** Installs a unit like {@link #install}, without p2's own check of the checksums that the repository names. */
    Execution installUnchecked(final String url, final String unit) throws IOException, InterruptedException {
        return this.installWith(Map.of("JAVA_TOOL_OPTIONS", "-Declipse.p2.checksums.disable=true"), url, unit);
    }

    private Execution installWith(final Map<String, String> environment, final String url, final String unit)
            throws IOException, InterruptedException {
        final var directory = directory();
        return this.run(directory, environment, url, "-installIU", unit, "-destination", directory + "/" + DESTINATION,
                "-profile", "probe");
    }

    private static String directory() {
        return "/work/" + UUID.randomUUID();
    }

    private Execution run(final String directory, final Map<String, String> environment, final String url,
            final String... arguments) throws IOException, InterruptedException {
        // The kit ignores its application and never shuts down unless it is told otherwise.
        final var script = """
                run=$1
                shift
                mkdir -p "$run/home" && cp -r /opt/rt "$run/rt" || exit 1
                exec timeout 120 java -Duser.home="$run/home" -Declipse.ignoreApp=false -Dosgi.noShutdown=false \
                    -Djavax.net.ssl.trustStore=%s -Djavax.net.ssl.trustStorePassword=%s \
                    -jar "$run"/rt/plugins/org.eclipse.equinox.launcher_*.jar -nosplash -consoleLog -data @none \
                    -application org.eclipse.equinox.p2.director "$@"
                """.formatted(TRUST_STORE, this.password);
        final var command = new ArrayList<>(List.of("bash", "-c", script, "director", directory, "-repository", url));
        command.addAll(List.of(arguments));
        return Execution.of("p2 director", this.container,
                ExecConfig.builder().command(command.toArray(String[]::new)).envVars(environment).build(), directory);
    }

    /** Adds the certificate in a file of the container to its {@link #TRUST_STORE}, which this makes if need be. */
    static void trust(final GenericContainer<?> container, final String password, final String alias,
            final String certificate) throws IOException, InterruptedException {
        final var result = container.execInContainer("keytool", "-importcert", "-noprompt", "-alias", alias, "-file",
                certificate, "-keystore", TRUST_STORE, "-storetype", "PKCS12", "-storepass", password);
        if (result.getExitCode() != 0) {
            throw new IllegalStateException("keytool failed: " + result.getStdout() + result.getStderr());
        }
    }
}
