package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.util.HashMap;
import java.util.Optional;
import java.util.UUID;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * pip or uv, in a container that stays up, both from the image of uv. Each {@link #install} has a project and a home
 * directory of its own, and so a cache of its own. It asks one host for its index and trusts only that host's
 * certificate: {@link Registry} for nucleus, or the upstream itself.
 */
final class PypiClient {

    static final String PIP = "pip";

    static final String UV = "uv";

    /** The file in an install's directory in which pip reports what it downloaded. */
    static final String REPORT = "report.json";

    private static final String CERTIFICATE = "/etc/index.pem";

    /** The mode of {@code ~/.netrc}, a regular file with rw-------, as operators are told to set it. */
    private static final int FOR_ITS_OWNER = 0b1_000_000_110_000_000;

    private final GenericContainer<?> container;
    private final String client;
    private final String address;

    /** Takes the client's command, {@link #PIP} or {@link #UV}, and the host and port of the index. */
    PypiClient(final Network network, final String client, final String address, final String certificate) {
        this.client = client;
        this.address = address;
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of(UV))).withNetwork(network)
                .withCopyToContainer(Transferable.of(certificate), CERTIFICATE).withCommand("sleep", "infinity");
        this.container.start();
    }

    /** Returns where a file of an installed project is in an install's directory. */
    String pathOf(final String file) {
        return (PIP.equals(this.client) ? "target/" : ".venv/lib/python3.14/site-packages/") + file;
    }

    /**
     * Installs a project with a repository of the host as its only index: pip into a directory of its own, uv as the
     * one dependency of a project that has no build system, so that nothing is built. A token goes where operators are
     * told to put it, into pip's {@code ~/.netrc} and into uv's environment.
     */
    Execution install(final String repository, final PypiPackage requested, final Optional<String> token)
            throws IOException, InterruptedException {
        final var directory = "/work/" + UUID.randomUUID();
        final var home = directory + "/home";
        final var project = directory + "/project";
        final var index = "https://" + this.address + "/" + repository + "/";
        final var variables = new HashMap<String, String>();
        variables.put("HOME", home);
        final String[] command;
        // One retry, and no look for a newer version, which would leave the network.
        if (PIP.equals(this.client)) {
            this.container.copyFileToContainer(Transferable.of("""
                    [global]
                    index-url = %s
                    """.formatted(index)), home + "/.config/pip/pip.conf");
            token.ifPresent(one -> this.container.copyFileToContainer(Transferable.of("""
                    machine %s
                    login %s
                    password %s
                    """.formatted(this.address.substring(0, this.address.indexOf(':')), Nucleus.USER, one),
                    FOR_ITS_OWNER), home + "/.netrc"));
            // The command starts in the project's directory, which has to exist by then.
            this.container.copyFileToContainer(Transferable.of(""), project + "/" + REPORT);
            variables.put("PIP_CERT", CERTIFICATE);
            variables.put("PIP_RETRIES", "1");
            variables.put("PIP_RESUME_RETRIES", "1");
            variables.put("PIP_NO_INPUT", "1");
            variables.put("PIP_DISABLE_PIP_VERSION_CHECK", "1");
            // Without it pip says nothing about a refused login, only that it found no version.
            variables.put("PIP_VERBOSE", "2");
            command = new String[] { "timeout", "120", PIP, "install", "--target", "target", "--report", REPORT,
                    requested.requirement() };
        } else {
            this.container.copyFileToContainer(Transferable.of("""
                    [project]
                    name = "probe"
                    version = "1.0.0"
                    requires-python = ">=3.14"
                    dependencies = ["%s"]

                    [[tool.uv.index]]
                    name = "nucleus"
                    url = "%s"
                    default = true
                    """.formatted(requested.requirement(), index)), project + "/pyproject.toml");
            token.ifPresent(one -> {
                variables.put("UV_INDEX_NUCLEUS_USERNAME", Nucleus.USER);
                variables.put("UV_INDEX_NUCLEUS_PASSWORD", one);
            });
            variables.put("SSL_CERT_FILE", CERTIFICATE);
            variables.put("UV_HTTP_RETRIES", "1");
            variables.put("UV_PYTHON", "/usr/local/bin/python3");
            variables.put("UV_PYTHON_DOWNLOADS", "never");
            command = new String[] { "timeout", "120", UV, "sync" };
        }
        return Execution.of(this.client, this.container,
                ExecConfig.builder().command(command).envVars(variables).workDir(project).build(), project);
    }
}
