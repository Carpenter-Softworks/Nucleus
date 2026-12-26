package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/** One Maven version, in a container that stays up. Each build has a local repository of its own. */
final class MavenClient implements AutoCloseable {

    private final GenericContainer<?> container;

    /** Takes the service of the version's image. */
    MavenClient(final Network network, final String service) {
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of(service))).withNetwork(network)
                .withCommand("sleep", "infinity");
        this.container.start();
    }

    /**
     * Validates a project that has the library as its one build extension, which Maven fetches without any plugin, with
     * nucleus's repository as the mirror of Maven Central. The environment is the build's own: a token goes there, as
     * {@code NUCLEUS_TOKEN}, and into no file.
     */
    Build build(final String repository, final Library library, final Map<String, String> environment,
            final String... options) throws IOException, InterruptedException {
        final var directory = "/work/" + UUID.randomUUID();
        final var server = Nucleus.RESTRICTED.equals(repository) ? """
                <servers>
                  <server>
                    <id>nucleus</id>
                    <username>ci</username>
                    <password>${env.NUCLEUS_TOKEN}</password>
                  </server>
                </servers>""" : "";
        this.container.copyFileToContainer(Transferable.of("""
                <settings>
                  <mirrors>
                    <mirror>
                      <id>nucleus</id>
                      <mirrorOf>central</mirrorOf>
                      <url>http://nucleus:8080/%s/</url>
                    </mirror>
                  </mirrors>
                  %s
                </settings>
                """.formatted(repository, server)), directory + "/settings.xml");
        this.container.copyFileToContainer(Transferable.of("""
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>probe</groupId>
                  <artifactId>probe</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <build>
                    <extensions>%s</extensions>
                  </build>
                </project>
                """.formatted(library.element("extension"))), directory + "/pom.xml");
        final var command =
                new ArrayList<>(List.of("timeout", "120", "mvn", "-B", "-ntp", "-s", directory + "/settings.xml", "-f",
                        directory + "/pom.xml", "-Dmaven.repo.local=" + directory + "/repository"));
        command.addAll(List.of(options));
        command.add("validate");
        final var result = this.container.execInContainer(
                ExecConfig.builder().command(command.toArray(String[]::new)).envVars(environment).build());
        return new Build(this.container, directory + "/repository/", result.getExitCode(),
                result.getStdout() + result.getStderr());
    }

    @Override
    public void close() {
        this.container.close();
    }

    /** A finished build: Maven's exit code and output, and its local repository. */
    record Build(GenericContainer<?> container, String localRepository, int exitCode, String output) {

        /** Returns the SHA-256 of a file of the local repository, or nothing if it is not there. */
        Optional<String> sha256(final String path) throws IOException, InterruptedException {
            final var result = this.container.execInContainer("sha256sum", this.localRepository + path);
            return result.getExitCode() == 0 ? Optional.of(result.getStdout().substring(0, 64)) : Optional.empty();
        }
    }
}
