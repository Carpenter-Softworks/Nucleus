package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * apt, in a Debian container of its own, so that each client has nothing installed and no list yet. It behaves like an
 * installed Debian: what the image adds to keep it small is removed, and so are its sources. The same image has
 * {@code dpkg-deb}, with which the tests {@link #build} their packages.
 */
final class AptClient {

    /** Where apt keeps the packages that it downloaded and has not installed, without its leading slash. */
    static final String ARCHIVES = "var/cache/apt/archives/";

    private static final String KEYRING = "/etc/apt/keyrings/e2e.pgp";

    private static final String MIRRORS = "/etc/apt/mirrors/e2e.list";

    private static final String ARCHIVE_CERTIFICATE = "/etc/apt/keyrings/elsewhere.pem";

    /** The mode of a file with a login, which only root can read. */
    private static final int OWNER_ONLY = 0b110_000_000;

    private final GenericContainer<?> container;

    AptClient(final Network network) throws IOException, InterruptedException {
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of("apt"))).withNetwork(network)
                .withCommand("sleep", "infinity");
        this.container.start();
        this.run("rm", "/etc/apt/apt.conf.d/docker-gzip-indexes", "/etc/apt/apt.conf.d/docker-no-languages",
                "/etc/apt/sources.list.d/debian.sources");
    }

    /** Returns the URL of nucleus's repository, without a slash at its end. */
    static String url(final String repository) {
        return "http://nucleus:8080/" + repository;
    }

    /** Makes this suite of nucleus's repository the client's only source, signed by the key of the certificate. */
    void use(final String repository, final String suite, final byte[] certificate) {
        this.source(url(repository) + "/", suite, certificate);
    }

    /**
     * Makes this suite the client's only source, through a list of mirrors in the order in which apt is to try them. A
     * further call replaces the list, and the source stays as it is. One mirror may be the archive on the host
     * {@link Upstream#ELSEWHERE}, whose certificate, as PEM, apt trusts for that host alone. apt has the settings that
     * {@code docs/operations.md} asks for: without them it gets from the archive what nucleus answers with a 404.
     */
    void useMirrors(final String suite, final byte[] certificate, final String archiveCertificate,
            final String... mirrors) {
        final var list = new StringBuilder();
        for (var i = 0; i < mirrors.length; i++) {
            list.append("%s\tpriority:%d\n".formatted(mirrors[i], i + 1));
        }
        this.container.copyFileToContainer(Transferable.of(list.toString()), MIRRORS);
        this.container.copyFileToContainer(Transferable.of(archiveCertificate), ARCHIVE_CERTIFICATE);
        this.container.copyFileToContainer(Transferable.of("""
                Acquire::https::%s::CaInfo "%s";
                Acquire::PDiffs "false";
                Acquire::CompressionTypes::Order { "xz"; "gz"; };
                """.formatted(Upstream.ELSEWHERE, ARCHIVE_CERTIFICATE)), "/etc/apt/apt.conf.d/e2e-mirrors");
        this.source("mirror+file:" + MIRRORS, suite, certificate);
    }

    /** Sets how long apt waits for an {@code http} server that sends nothing. */
    void httpTimeout(final Duration timeout) {
        this.container.copyFileToContainer(
                Transferable.of("Acquire::http::Timeout \"%d\";%n".formatted(timeout.toSeconds())),
                "/etc/apt/apt.conf.d/e2e-timeout");
    }

    private void source(final String uri, final String suite, final byte[] certificate) {
        this.container.copyFileToContainer(Transferable.of(certificate), KEYRING);
        this.container.copyFileToContainer(
                Transferable.of("deb [signed-by=%s] %s %s main%n".formatted(KEYRING, uri, suite)),
                "/etc/apt/sources.list.d/nucleus.list");
    }

    /**
     * Gives apt the token for the repository, in a file as operators are told to. The scheme is named since apt sends a
     * login without one over https only.
     */
    void logIn(final String repository, final String token) {
        this.container.copyFileToContainer(Transferable.of("""
                machine %s/
                login %s
                password %s
                """.formatted(url(repository), Nucleus.USER, token), OWNER_ONLY), "/etc/apt/auth.conf.d/nucleus.conf");
    }

    /** Runs {@code apt-get update}, which fails here at any list that it could not get. */
    Execution update() throws IOException, InterruptedException {
        return this.aptGet(List.of("update", "--error-on=any"));
    }

    /** Runs {@code apt-get install} for the packages. */
    Execution install(final AptPackage... packages) throws IOException, InterruptedException {
        final var arguments = new ArrayList<>(List.of("install", "--yes", "--no-install-recommends"));
        for (final var one : packages) {
            arguments.add(one.name());
        }
        return this.aptGet(arguments);
    }

    /** Returns Debian's name of the architecture that the client runs on. */
    String architecture() throws IOException, InterruptedException {
        return this.run("dpkg", "--print-architecture").strip();
    }

    /**
     * Makes apt also print what its download method reports, with {@code %20} for a space. Only that says why apt tries
     * a download again.
     */
    void reportDownloads() {
        this.container.copyFileToContainer(Transferable.of("Debug::pkgAcquire::Worker \"true\";\n"),
                "/etc/apt/apt.conf.d/e2e-report");
    }

    /** Returns the version of apt that the client runs. */
    String version() throws IOException, InterruptedException {
        return this.run("dpkg-query", "--show", "--showformat=${Version}", "apt");
    }

    /** Returns a package of this name that installs the content as {@link AptPackage#installedFile}. */
    AptPackage build(final String name, final byte[] content) throws IOException, InterruptedException {
        final var directory = "/build/" + name;
        final var control = """
                Package: %s
                Version: %s
                Architecture: all
                Maintainer: nucleus e2e <e2e@example.invalid>
                Description: random content
                """.formatted(name, AptPackage.VERSION);
        this.container.copyFileToContainer(Transferable.of(control), directory + "/DEBIAN/control");
        this.container.copyFileToContainer(Transferable.of(content), directory + "/usr/share/" + name + "/content.bin");
        this.run("dpkg-deb", "--root-owner-group", "--build", directory, directory + ".deb");
        final byte[] file = this.container.copyFileFromContainer(directory + ".deb", in -> in.readAllBytes());
        return new AptPackage(name, file, Library.checksum("SHA-256", content), control);
    }

    private Execution aptGet(final List<String> arguments) throws IOException, InterruptedException {
        final var command = new ArrayList<>(List.of("timeout", "120", "apt-get"));
        command.addAll(arguments);
        final var config = ExecConfig.builder().command(command.toArray(String[]::new))
                .envVars(Map.of("DEBIAN_FRONTEND", "noninteractive")).build();
        // The files that the tests read afterwards are named from the root.
        return Execution.of("apt", this.container, config, "");
    }

    /** Runs a command that has to succeed and returns what it printed. */
    private String run(final String... command) throws IOException, InterruptedException {
        final var result = this.container.execInContainer(command);
        if (result.getExitCode() != 0) {
            throw new IllegalStateException(result.getStdout() + result.getStderr());
        }
        return result.getStdout();
    }
}
