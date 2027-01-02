package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import java.util.stream.Stream;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * nucleus, as {@code nucleus} on port 8080, and its PostgreSQL. For each {@link Format} it has one repository for each
 * {@link Behaviour}, {@link Format#repository}, and one that is read with {@link #token} only,
 * {@link Format#restricted}. The apt ones of {@link Behaviour#PLAIN} deny {@link #APT_DENIED_PACKAGE}.
 *
 * <p>
 * {@link #P2_DENIED} is a p2 repository that denies the bundle {@link #DENIED_BUNDLE}, and {@link #MAVEN_DENIED} a
 * Maven repository that denies it under its Maven coordinates.
 *
 * <p>
 * {@link #PYPI_PROXIED} is a PyPI repository for a proxy index of uv: it is read with the token only, and its
 * {@code artifactBaseUrl} is {@link PypiPackage#ARTIFACT_BASE_URL}.
 *
 * <p>
 * For container images it also has {@link #OCI_DENIED} and, on further hosts, {@link #OCI_OPEN}, {@link #MIRROR} and
 * {@link #MIRROR_RESTRICTED}.
 */
final class Nucleus {

    /** A p2 repository with a deny rule, over the upstream that answers well. */
    static final String P2_DENIED = "p2-denied";

    /** A Maven repository with a deny rule, over the upstream that answers well. */
    static final String MAVEN_DENIED = "maven-denied";

    /** The id of the bundle that {@link #P2_DENIED} and {@link #MAVEN_DENIED} deny. */
    static final String DENIED_BUNDLE = P2Site.ID_PREFIX + "denied";

    /**
     * A PyPI repository whose page links a file below {@link PypiPackage#ARTIFACT_BASE_URL} where a proxy index of uv
     * looks for it.
     */
    static final String PYPI_PROXIED = "pypi-proxied";

    /** Denies every image below {@code denied/}. */
    static final String OCI_DENIED = "oci-denied";

    /** On the host that it shares with the restricted OCI repository. */
    static final String OCI_OPEN = "oci-open";

    /** At the root of its host, and denies {@code library/denied}. */
    static final String MIRROR = "mirror";

    /** At the root of its host, and read with the token only. */
    static final String MIRROR_RESTRICTED = "mirror-restricted";

    /** A package that the apt repositories of {@link Behaviour#PLAIN} do not serve. */
    static final String APT_DENIED_PACKAGE = "denied-package";

    /** The user name sent with a token: nucleus ignores it, and it occurs nowhere else, so a test can look for it. */
    static final String USER = "e2e-reader";

    /** What Maven and dependency-check print when nucleus cuts off a response that they read. */
    static final String CUT_OFF = "Premature end of Content-Length delimited message body";

    private static final String STORE = "/var/lib/nucleus";

    private static final String CONFIGURATION = "/etc/nucleus/nucleus.yaml";

    private static final String CERTIFICATES = "/etc/nucleus/ca.pem";

    private final String token;
    private final GenericContainer<?> database;
    private final GenericContainer<?> application;

    Nucleus(final Network network, final Upstream upstream) {
        final var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        this.token = "nucleus_" + HexFormat.of().formatHex(bytes);
        final var password = UUID.randomUUID().toString();
        this.database = new GenericContainer<>(DockerImageName.parse(Images.of("postgres"))).withNetwork(network)
                .withNetworkAliases("postgres")
                .withEnv(Map.of("POSTGRES_USER", "nucleus", "POSTGRES_DB", "nucleus", "POSTGRES_PASSWORD", password))
                .waitingFor(Wait.forSuccessfulCommand("pg_isready -h 127.0.0.1 -U nucleus -d nucleus"));
        Containers.start(this.database);
        this.application = new GenericContainer<>(DockerImageName.parse(Images.of("jre"))).withNetwork(network)
                .withNetworkAliases("nucleus")
                .withCopyToContainer(MountableFile.forHostPath("../app/target/quarkus-app"), "/opt/nucleus")
                .withCopyToContainer(Transferable.of(configuration(upstream.address(), this.token)), CONFIGURATION)
                .withEnv("UPSTREAM_PASSWORD", upstream.password())
                .withCopyToContainer(Transferable.of(upstream.certificate()), CERTIFICATES)
                // nucleus keeps 1 GiB of the store's file system free: a smaller one would refuse every download.
                .withTmpFs(Map.of(STORE, "rw,size=2g"))
                .withEnv(Map.of("QUARKUS_DATASOURCE_JDBC_URL", "jdbc:postgresql://postgres:5432/nucleus",
                        "QUARKUS_DATASOURCE_USERNAME", "nucleus", "QUARKUS_DATASOURCE_PASSWORD", password,
                        "NUCLEUS_CONFIG_FILE", CONFIGURATION, "QUARKUS_HTTP_ACCESS_LOG_ENABLED", "true"))
                .withCommand("java", "-jar", "/opt/nucleus/quarkus-run.jar")
                .waitingFor(Wait.forSuccessfulCommand("bash -c ': </dev/tcp/127.0.0.1/8080'")
                        .withStartupTimeout(Duration.ofMinutes(2)));
        Containers.start(this.application);
    }

    /** Returns how a line of the access log shows a GET of this path in a repository, and its status. */
    static String request(final String repository, final String path, final int status) {
        return "\"GET /" + repository + "/" + path + " HTTP/1.1\" " + status + " ";
    }

    /** Returns the token that reads the restricted repositories. */
    String token() {
        return this.token;
    }

    /**
     * Returns the cached paths of a repository that begin with a segment, as nucleus's index in PostgreSQL has them, in
     * their order. Neither may hold a character that SQL would read.
     */
    List<String> cachedPaths(final String repository, final String first) throws IOException, InterruptedException {
        final var result = this.database.execInContainer("psql", "-U", "nucleus", "-d", "nucleus", "-At", "-v",
                "ON_ERROR_STOP=1", "-c", "SELECT path FROM cache_entry WHERE repository = '" + repository
                        + "' AND path LIKE '" + first + "/%' ORDER BY path");
        if (result.getExitCode() != 0) {
            throw new IllegalStateException(result.getStderr());
        }
        return result.getStdout().lines().toList();
    }

    /** Runs the action while nucleus is paused: it still accepts a connection, and answers nothing on it. */
    <T> T whilePaused(final Containers.Action<T> action) throws IOException, InterruptedException {
        return Containers.whilePaused(this.application, action);
    }

    /** Returns the output of nucleus so far, its access log included. */
    String log() {
        return this.application.getLogs();
    }

    /**
     * Returns nucleus's log once it holds each text, or as it is after five seconds: a line can follow the response.
     */
    String logWith(final String... texts) throws InterruptedException {
        return this.logOnce(log -> Stream.of(texts).allMatch(log::contains));
    }

    /**
     * Returns how many lines of nucleus's log hold the text, once they are as many as expected, or as it is after five
     * seconds.
     */
    long logLines(final String text, final int expected) throws InterruptedException {
        final ToLongFunction<String> count = log -> log.lines().filter(line -> line.contains(text)).count();
        return count.applyAsLong(this.logOnce(log -> count.applyAsLong(log) >= expected));
    }

    private String logOnce(final Predicate<String> complete) throws InterruptedException {
        final var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        var log = this.log();
        while (!complete.test(log) && System.nanoTime() < deadline) {
            Thread.sleep(Duration.ofMillis(100));
            log = this.log();
        }
        return log;
    }

    /**
     * Asserts that nucleus cut off a file in the repository of a behaviour after it had begun to answer with 200: a
     * line with the text for that behaviour, the repository and the cached path, and no other status in the access log.
     * The file is what the client asked for, which need not be part of the cached path. The label names the client in a
     * failure.
     */
    void assertCutOff(final String label, final Format format, final Behaviour behaviour, final String file,
            final String cachedPath) throws InterruptedException {
        final var event = switch (behaviour) {
            case CORRUPT, SPOILED -> "Security event, no content: UntrustedContentException";
            case TRUNCATED, INTERRUPTED -> "No content: BrokenBodyException";
            default -> throw new IllegalArgumentException(behaviour + " cuts nothing off");
        };
        final var repository = format.repository(behaviour);
        final var path = "path=" + cachedPath + "]";
        final var key = "ResourceKey[repository=" + repository + ",";
        final var request = "\"GET " + format.requestPath(repository, file) + " HTTP/1.1\" ";
        final var lines =
                this.logWith(path, request).lines().filter(line -> line.contains(file) || line.contains(path)).toList();
        assertTrue(lines.stream().anyMatch(line -> line.contains(event) && line.contains(key) && line.contains(path)),
                label + ": " + lines);
        final var answers = lines.stream().filter(line -> line.contains(request)).toList();
        assertFalse(answers.isEmpty(), label + ": " + lines);
        assertTrue(answers.stream().allMatch(line -> line.contains(request + "200 ")), label + ": " + answers);
    }

    /**
     * Asserts that the log holds the token in no form, nor the user name. The file of the repository is what was asked
     * for with the token: without its line, the log was read too early. The label names the client in a failure.
     */
    void assertHidesToken(final String label, final String repository, final String file) throws InterruptedException {
        final var line = request(repository, file, 200);
        final var log = this.logWith(line);
        assertTrue(log.contains(line), label + ": " + line);
        this.assertWithoutToken(label, log);
        assertFalse(log.contains(USER), label + ": the user name was found");
    }

    /**
     * Asserts that a text holds the token neither as it is, nor in Base64, nor as a Basic login, nor its SHA-256. A
     * failure names the form, and does not print the text.
     */
    void assertWithoutToken(final String label, final String text) {
        Map.of("the token", this.token, "the token in Base64", base64(this.token), "the Basic login",
                base64(USER + ":" + this.token), "the SHA-256 of the token",
                Library.checksum("SHA-256", this.token.getBytes(StandardCharsets.US_ASCII)))
                .forEach((form, value) -> assertFalse(text.contains(value), label + ": " + form + " was found"));
    }

    static String base64(final String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.US_ASCII));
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
        final var plain = Behaviour.PLAIN.segment() + "/";
        for (final var format : Format.values()) {
            for (final var behaviour : Behaviour.values()) {
                yaml.append(repository(format.repository(behaviour), format, behaviour, behaviour.segment() + "/",
                        "anonymous", upstreamAddress)).append(format.keys(behaviour));
            }
            final var restricted = format.restricted();
            yaml.append(repository(restricted, format, publicUrl(format.restrictedHost(), restricted), Behaviour.PLAIN,
                    plain + format.restrictedFiles(), "ci", upstreamAddress)).append(format.keys(Behaviour.PLAIN));
        }
        yaml.append(repository(P2_DENIED, Format.P2, Behaviour.PLAIN, plain, "anonymous", upstreamAddress))
                .append("    deniedPaths: [plugins/%s]%n".formatted(DENIED_BUNDLE));
        yaml.append(repository(MAVEN_DENIED, Format.MAVEN, Behaviour.PLAIN, plain, "anonymous", upstreamAddress))
                .append("    deniedPaths: [%s]%n".formatted(P2Site.mavenDirectory(DENIED_BUNDLE)));
        yaml.append(repository(PYPI_PROXIED, Format.PYPI, Behaviour.PLAIN, plain, "ci", upstreamAddress))
                .append("    artifactBaseUrl: %s%n".formatted(PypiPackage.ARTIFACT_BASE_URL));
        yaml.append(repository(OCI_DENIED, Format.OCI, Behaviour.PLAIN, plain, "anonymous", upstreamAddress))
                .append("    deniedPaths: [denied]\n");
        yaml.append(repository(OCI_OPEN, Format.OCI, publicUrl(Registry.MIXED, OCI_OPEN), Behaviour.PLAIN, plain,
                "anonymous", upstreamAddress));
        yaml.append(repository(MIRROR, Format.OCI, "https://" + Registry.MIRROR + "/", Behaviour.PLAIN, plain,
                "anonymous", upstreamAddress)).append("    deniedPaths: [library/denied]\n");
        yaml.append(repository(MIRROR_RESTRICTED, Format.OCI, "https://" + Registry.MIRROR_RESTRICTED + "/",
                Behaviour.PLAIN, plain, "ci", upstreamAddress));
        return yaml.toString();
    }

    private static String publicUrl(final String host, final String name) {
        return "https://" + host + "/" + name + "/";
    }

    private static String repository(final String name, final Format format, final Behaviour behaviour,
            final String path, final String access, final String upstreamAddress) {
        return repository(name, format, publicUrl(format.host(), name), behaviour, path, access, upstreamAddress);
    }

    private static String repository(final String name, final Format format, final String publicUrl,
            final Behaviour behaviour, final String path, final String access, final String upstreamAddress) {
        final var allowedHosts = behaviour == Behaviour.MOVED
                ? "        allowedHosts: ['files:%d']%n".formatted(UpstreamServer.PORT) : "";
        return """
                  %1$s:
                    format: %7$s
                    publicUrl: %8$s
                    access: [%2$s]
                    upstreams:
                      - url: https://upstream:%3$d/%4$s
                        privateAddresses: ['%5$s/32']
                        caFile: %6$s
                """.formatted(name, access, UpstreamServer.PORT, path, upstreamAddress, CERTIFICATES, format.label(),
                publicUrl) + allowedHosts;
    }
}
