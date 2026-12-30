package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * nucleus, as {@code nucleus} on port 8080, and its PostgreSQL. It has one Maven repository for each {@link Behaviour},
 * named like its segment, and {@link #RESTRICTED}, which is read with {@link #token} only. It has the same for NVD's
 * data feeds: {@link #nvd} and {@link #NVD_RESTRICTED}. For npm it has {@link #npm} and {@link #NPM_RESTRICTED}, whose
 * clients reach nucleus through {@link Registry}, and for PyPI {@link #pypi} and {@link #PYPI_RESTRICTED}, likewise.
 *
 * <p>
 * For p2 it has {@link #p2}, whose clients reach it through {@link Registry} too.
 *
 * <p>
 * {@link #P2_DENIED} is a p2 repository that denies the bundle {@link #DENIED_BUNDLE}, and {@link #MAVEN_DENIED} a
 * Maven repository that denies it under its Maven coordinates.
 *
 * <p>
 * For container images it has {@link #oci} and {@link #OCI_DENIED} and, on further hosts, {@link #OCI_RESTRICTED},
 * {@link #OCI_OPEN}, {@link #MIRROR} and {@link #MIRROR_RESTRICTED}.
 *
 * <p>
 * For apt it has {@link #apt}, whose plain one denies {@link #APT_DENIED_PACKAGE}, and {@link #APT_RESTRICTED}.
 */
final class Nucleus {

    static final String RESTRICTED = "restricted";

    static final String NVD_RESTRICTED = "nvd-restricted";

    static final String NPM_RESTRICTED = "npm-restricted";

    static final String PYPI_RESTRICTED = "pypi-restricted";

    /** A p2 repository with a deny rule, over the upstream that answers well. */
    static final String P2_DENIED = "p2-denied";

    /** A Maven repository with a deny rule, over the upstream that answers well. */
    static final String MAVEN_DENIED = "maven-denied";

    /** The id of the bundle that {@link #P2_DENIED} and {@link #MAVEN_DENIED} deny. */
    static final String DENIED_BUNDLE = P2Site.ID_PREFIX + "denied";

    /** Denies every image below {@code denied/}. */
    static final String OCI_DENIED = "oci-denied";

    /** Read with the token only, on the host that it shares with {@link #OCI_OPEN}. */
    static final String OCI_RESTRICTED = "oci-restricted";

    static final String OCI_OPEN = "oci-open";

    /** At the root of its host, and denies {@code library/denied}. */
    static final String MIRROR = "mirror";

    /** At the root of its host, and read with the token only. */
    static final String MIRROR_RESTRICTED = "mirror-restricted";

    static final String APT_RESTRICTED = "apt-restricted";

    /** A package that the apt repository of {@link Behaviour#PLAIN} does not serve. */
    static final String APT_DENIED_PACKAGE = "denied-package";

    /**
     * Where {@link #NVD_RESTRICTED} has its files upstream, a directory of its own: the names of the feeds are fixed,
     * and tests count the requests for them.
     */
    static final String NVD_RESTRICTED_FILES = NVD_RESTRICTED + "/";

    /** The user name sent with a token: nucleus ignores it, and it occurs nowhere else, so a test can look for it. */
    static final String USER = "e2e-reader";

    /** What Maven and dependency-check print when nucleus cuts off a response that they read. */
    static final String CUT_OFF = "Premature end of Content-Length delimited message body";

    private static final String STORE = "/var/lib/nucleus";

    private static final String CONFIGURATION = "/etc/nucleus/nucleus.yaml";

    private static final String CERTIFICATES = "/etc/nucleus/ca.pem";

    /**
     * So short that a test can wait it out and see nucleus ask for an {@code InRelease} again, and long enough that it
     * does not pass within one update: nucleus cuts times to whole seconds.
     */
    private static final String APT_TTL = "    ttl: 5 seconds\n";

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

    /** Returns the name of the NVD repository whose upstream behaves this way. */
    static String nvd(final Behaviour behaviour) {
        return "nvd-" + behaviour.segment();
    }

    /** Returns the name of the npm repository whose upstream behaves this way. */
    static String npm(final Behaviour behaviour) {
        return "npm-" + behaviour.segment();
    }

    /** Returns the name of the PyPI repository whose upstream behaves this way. */
    static String pypi(final Behaviour behaviour) {
        return "pypi-" + behaviour.segment();
    }

    /** Returns the name of the p2 repository whose upstream behaves this way. */
    static String p2(final Behaviour behaviour) {
        return "p2-" + behaviour.segment();
    }

    /** Returns the name of the OCI repository on {@link Registry#IMAGES} whose upstream behaves this way. */
    static String oci(final Behaviour behaviour) {
        return "oci-" + behaviour.segment();
    }

    /** Returns the name of the apt repository whose upstream behaves this way. */
    static String apt(final Behaviour behaviour) {
        return "apt-" + behaviour.segment();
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
     * Asserts that nucleus refused a file after it had begun to answer with 200: a line that starts with the event and
     * names the repository and the cached path, and no other status in the access log. The file is what the client
     * asked for, which need not be part of the cached path. The label names the client in a failure.
     */
    void assertCutOff(final String label, final String repository, final String file, final String cachedPath,
            final String event) throws InterruptedException {
        this.assertRefused(label, repository, file, "/" + repository + "/" + file, cachedPath, event);
    }

    /**
     * Like {@link #assertCutOff(String, String, String, String, String)}, for a client whose request path does not
     * begin with the repository's name, as under {@code /v2/}.
     */
    void assertCutOff(final String label, final String repository, final URI requestPath, final String cachedPath,
            final String event) throws InterruptedException {
        this.assertRefused(label, repository, requestPath.getPath(), requestPath.getPath(), cachedPath, event);
    }

    private void assertRefused(final String label, final String repository, final String file, final String requestPath,
            final String cachedPath, final String event) throws InterruptedException {
        final var path = "path=" + cachedPath + "]";
        final var key = "ResourceKey[repository=" + repository + ",";
        final var request = "\"GET " + requestPath + " HTTP/1.1\" ";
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
        for (final var behaviour : Behaviour.values()) {
            final var path = behaviour.segment() + "/";
            yaml.append(repository(behaviour.segment(), "maven", behaviour, path, "anonymous", upstreamAddress));
            yaml.append(repository(nvd(behaviour), "nvd", behaviour, path, "anonymous", upstreamAddress));
            yaml.append(repository(npm(behaviour), "npm", behaviour, path, "anonymous", upstreamAddress));
            yaml.append(repository(pypi(behaviour), "pypi", behaviour, path, "anonymous", upstreamAddress));
            yaml.append(repository(p2(behaviour), "p2", behaviour, path, "anonymous", upstreamAddress));
            yaml.append(repository(apt(behaviour), "apt", behaviour, path, "anonymous", upstreamAddress))
                    .append(APT_TTL);
            if (behaviour == Behaviour.PLAIN) {
                yaml.append("    deniedPaths: [").append(APT_DENIED_PACKAGE).append("]\n");
            }
        }
        final var plain = Behaviour.PLAIN.segment() + "/";
        yaml.append(repository(P2_DENIED, "p2", Behaviour.PLAIN, plain, "anonymous", upstreamAddress))
                .append("    deniedPaths: [plugins/%s]%n".formatted(DENIED_BUNDLE));
        yaml.append(repository(MAVEN_DENIED, "maven", Behaviour.PLAIN, plain, "anonymous", upstreamAddress))
                .append("    deniedPaths: [%s]%n".formatted(P2Site.mavenDirectory(DENIED_BUNDLE)));
        yaml.append(repository(RESTRICTED, "maven", Behaviour.PLAIN, plain, "ci", upstreamAddress));
        yaml.append(repository(NVD_RESTRICTED, "nvd", Behaviour.PLAIN, plain + NVD_RESTRICTED_FILES, "ci",
                upstreamAddress));
        yaml.append(repository(NPM_RESTRICTED, "npm", Behaviour.PLAIN, plain, "ci", upstreamAddress));
        yaml.append(repository(PYPI_RESTRICTED, "pypi", Behaviour.PLAIN, plain, "ci", upstreamAddress));
        yaml.append(repository(APT_RESTRICTED, "apt", Behaviour.PLAIN, plain, "ci", upstreamAddress)).append(APT_TTL);
        yaml.append(imageRepositories(upstreamAddress));
        return yaml.toString();
    }

    private static String imageRepositories(final String upstreamAddress) {
        final var yaml = new StringBuilder();
        final var images = "https://" + Registry.IMAGES + "/";
        for (final var behaviour : Behaviour.values()) {
            final var name = oci(behaviour);
            yaml.append(repository(name, "oci", images + name + "/", behaviour, behaviour.segment() + "/", "anonymous",
                    upstreamAddress));
            if (behaviour == Behaviour.CHALLENGED) {
                // Further keys of the upstream, which ends the repository.
                yaml.append("""
                        tokenHost: 'tokens:%d'
                        credentials:
                          username: %s
                          password: {env: UPSTREAM_PASSWORD}
                          readsOnlyPublic: true
                        """.formatted(UpstreamServer.PORT, UpstreamServer.USER).indent(8));
            }
        }
        final var plain = Behaviour.PLAIN.segment() + "/";
        yaml.append(repository(OCI_DENIED, "oci", images + OCI_DENIED + "/", Behaviour.PLAIN, plain, "anonymous",
                upstreamAddress)).append("    deniedPaths: [denied]\n");
        final var mixed = "https://" + Registry.MIXED + "/";
        yaml.append(repository(OCI_RESTRICTED, "oci", mixed + OCI_RESTRICTED + "/", Behaviour.PLAIN, plain, "ci",
                upstreamAddress));
        yaml.append(repository(OCI_OPEN, "oci", mixed + OCI_OPEN + "/", Behaviour.PLAIN, plain, "anonymous",
                upstreamAddress));
        yaml.append(repository(MIRROR, "oci", "https://" + Registry.MIRROR + "/", Behaviour.PLAIN, plain, "anonymous",
                upstreamAddress)).append("    deniedPaths: [library/denied]\n");
        yaml.append(repository(MIRROR_RESTRICTED, "oci", "https://" + Registry.MIRROR_RESTRICTED + "/", Behaviour.PLAIN,
                plain, "ci", upstreamAddress));
        return yaml.toString();
    }

    private static String repository(final String name, final String format, final Behaviour behaviour,
            final String path, final String access, final String upstreamAddress) {
        final var host = Set.of("npm", "pypi", "p2").contains(format) ? Registry.ADDRESS : "nucleus:8080";
        return repository(name, format, "https://" + host + "/" + name + "/", behaviour, path, access, upstreamAddress);
    }

    private static String repository(final String name, final String format, final String publicUrl,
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
                """.formatted(name, access, UpstreamServer.PORT, path, upstreamAddress, CERTIFICATES, format, publicUrl)
                + allowedHosts;
    }
}
