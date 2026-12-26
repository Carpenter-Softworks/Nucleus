package de.vptr.nucleus.e2e;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.ToStringConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * nucleus, as {@code nucleus} on port 8080, and its PostgreSQL. It has one Maven repository for each {@link Behaviour},
 * named like its segment, and {@link #RESTRICTED}, which is read with {@link #token} only.
 */
final class Nucleus {

    static final String RESTRICTED = "restricted";

    private static final String STORE = "/var/lib/nucleus";

    private static final String CONFIGURATION = "/etc/nucleus/nucleus.yaml";

    private static final String CERTIFICATES = "/etc/nucleus/ca.pem";

    private final String token;
    private final GenericContainer<?> application;

    Nucleus(final Network network, final Upstream upstream) {
        final var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        this.token = "nucleus_" + HexFormat.of().formatHex(bytes);
        final var password = UUID.randomUUID().toString();
        final var database = new GenericContainer<>(DockerImageName.parse(Images.of("postgres"))).withNetwork(network)
                .withNetworkAliases("postgres")
                .withEnv(Map.of("POSTGRES_USER", "nucleus", "POSTGRES_DB", "nucleus", "POSTGRES_PASSWORD", password))
                .waitingFor(Wait.forSuccessfulCommand("pg_isready -h 127.0.0.1 -U nucleus -d nucleus"));
        database.start();
        // A failed start removes the container, so its output is collected while it runs.
        final var startup = new ToStringConsumer();
        this.application = new GenericContainer<>(DockerImageName.parse(Images.of("jre"))).withNetwork(network)
                .withNetworkAliases("nucleus")
                .withCopyToContainer(MountableFile.forHostPath("../app/target/quarkus-app"), "/opt/nucleus")
                .withCopyToContainer(Transferable.of(configuration(upstream.address(), this.token)), CONFIGURATION)
                .withCopyToContainer(Transferable.of(upstream.certificate()), CERTIFICATES)
                // nucleus keeps 1 GiB of the store's file system free: a smaller one would refuse every download.
                .withTmpFs(Map.of(STORE, "rw,size=2g"))
                .withEnv(Map.of("QUARKUS_DATASOURCE_JDBC_URL", "jdbc:postgresql://postgres:5432/nucleus",
                        "QUARKUS_DATASOURCE_USERNAME", "nucleus", "QUARKUS_DATASOURCE_PASSWORD", password,
                        "NUCLEUS_CONFIG_FILE", CONFIGURATION, "QUARKUS_HTTP_ACCESS_LOG_ENABLED", "true"))
                .withCommand("java", "-jar", "/opt/nucleus/quarkus-run.jar")
                .waitingFor(Wait.forSuccessfulCommand("bash -c ': </dev/tcp/127.0.0.1/8080'")
                        .withStartupTimeout(Duration.ofMinutes(2)))
                .withLogConsumer(startup);
        try {
            this.application.start();
        } catch (final RuntimeException e) {
            // Without a logging provider, what Testcontainers logs about the container is lost.
            final var output = startup.toUtf8String();
            throw new IllegalStateException(output.isEmpty() ? "nucleus wrote nothing" : output, e);
        }
    }

    /** Returns the token that reads {@link #RESTRICTED}. */
    String token() {
        return this.token;
    }

    /** Returns the output of nucleus so far, its access log included. */
    String log() {
        return this.application.getLogs();
    }

    private static String configuration(final String upstreamAddress, final String token) {
        final var yaml = new StringBuilder("""
                store:
                  directory: %s
                  quota: 1 GiB
                tokens:
                  ci:
                    sha256: '%s'
                    expires: %s
                repositories:
                """.formatted(STORE, Library.checksum("SHA-256", token.getBytes(StandardCharsets.US_ASCII)),
                LocalDate.now(ZoneOffset.UTC).plusWeeks(1)));
        for (final var behaviour : Behaviour.values()) {
            yaml.append(repository(behaviour.segment(), behaviour, "anonymous", upstreamAddress));
        }
        return yaml.append(repository(RESTRICTED, Behaviour.PLAIN, "ci", upstreamAddress)).toString();
    }

    private static String repository(final String name, final Behaviour behaviour, final String access,
            final String upstreamAddress) {
        final var allowedHosts = behaviour == Behaviour.MOVED
                ? "        allowedHosts: ['files:%d']%n".formatted(UpstreamServer.PORT) : "";
        return """
                  %1$s:
                    format: maven
                    publicUrl: https://nucleus:8080/%1$s/
                    access: [%2$s]
                    upstreams:
                      - url: https://upstream:%3$d/%4$s/
                        privateAddresses: ['%5$s/32']
                        caFile: %6$s
                """.formatted(name, access, UpstreamServer.PORT, behaviour.segment(), upstreamAddress, CERTIFICATES)
                + allowedHosts;
    }
}
