package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * npm or pnpm, in a container that stays up. Each {@link #install} has a project and a home directory of its own, and
 * so a cache of its own. It reaches nucleus through {@link Registry}, and trusts that certificate only.
 */
final class NpmClient {

    private static final String CERTIFICATE = "/etc/registry.pem";

    /** The variable of an install that holds the token in Base64, the password of its login. */
    static final String PASSWORD_VARIABLE = "NUCLEUS_TOKEN_BASE64";

    private final GenericContainer<?> container;
    private final String service;

    /** Takes the service of the client's image, which is also its command. */
    NpmClient(final Network network, final String service, final Registry registry) {
        this.service = service;
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of(service))).withNetwork(network)
                .withCopyToContainer(Transferable.of(registry.certificate()), CERTIFICATE)
                .withCommand("sleep", "infinity");
        this.container.start();
    }

    /**
     * Installs a project that depends on these packages, with nucleus's repository as its registry. The environment is
     * the install's own: with {@link #PASSWORD_VARIABLE} in it, the user's {@code .npmrc} has a login that names the
     * variable, as operators are told to write it, and the token goes into no file.
     */
    Install install(final String repository, final List<NpmPackage> packages, final Map<String, String> environment)
            throws IOException, InterruptedException {
        final var directory = "/work/" + UUID.randomUUID();
        final var home = directory + "/home";
        final var project = directory + "/project";
        // No audit, no funding message and no update check, which nucleus does not serve or which would leave the
        // network. One retry, and soon. pnpm takes only the registry and the cafile from this file, and the rest of
        // what it needs from the environment.
        final var login = environment.containsKey(PASSWORD_VARIABLE) ? """
                //%1$s/%2$s/:username=%3$s
                //%1$s/%2$s/:_password=${%4$s}
                """.formatted(Registry.ADDRESS, repository, Nucleus.USER, PASSWORD_VARIABLE) : "";
        this.container.copyFileToContainer(Transferable.of("""
                registry=https://%s/%s/
                cafile=%s
                audit=false
                fund=false
                update-notifier=false
                fetch-retries=1
                fetch-retry-mintimeout=1000
                fetch-retry-maxtimeout=1000
                %s""".formatted(Registry.ADDRESS, repository, CERTIFICATE, login)), home + "/.npmrc");
        this.container.copyFileToContainer(Transferable.of("""
                {"name":"probe","version":"1.0.0","dependencies":{%s}}
                """.formatted(packages.stream().map(one -> "\"%s\":\"%s\"".formatted(one.name(), NpmPackage.VERSION))
                .collect(Collectors.joining(",")))), project + "/package.json");
        final var variables = new HashMap<>(environment);
        variables.putAll(Map.of("HOME", home, "PNPM_HOME", home + "/pnpm", "pnpm_config_update_notifier", "false",
                "pnpm_config_fetch_retries", "1", "pnpm_config_fetch_retry_mintimeout", "1000",
                "pnpm_config_fetch_retry_maxtimeout", "1000"));
        final var command = ExecConfig.builder().command(new String[] { "timeout", "120", this.service, "install" })
                .envVars(variables).workDir(project).build();
        return Install.run(this.service, this.container, command, project);
    }

    /** A finished install: the client's exit code and output, which names the client first, and its project. */
    record Install(String service, GenericContainer<?> container, ExecConfig command, String project, int exitCode,
            String output) {

        private static Install run(final String service, final GenericContainer<?> container, final ExecConfig command,
                final String project) throws IOException, InterruptedException {
            final var result = container.execInContainer(command);
            return new Install(service, container, command, project, result.getExitCode(),
                    service + "\n" + result.getStdout() + result.getStderr());
        }

        /** Runs the same install once more, on the same project and cache. */
        Install again() throws IOException, InterruptedException {
            return run(this.service, this.container, this.command, this.project);
        }

        /** Returns the SHA-256 of a file of an installed package, or nothing if it is not there. */
        Optional<String> sha256(final NpmPackage installed, final String file)
                throws IOException, InterruptedException {
            final var result = this.container.execInContainer("sha256sum",
                    this.project + "/node_modules/" + installed.name() + "/" + file);
            return result.getExitCode() == 0 ? Optional.of(result.getStdout().substring(0, 64)) : Optional.empty();
        }

        /** Returns a file of the project, such as its lockfile. */
        String read(final String file) {
            return this.container.copyFileFromContainer(this.project + "/" + file,
                    in -> new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
