package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/** One Maven version, in a container that stays up. Each {@link #build} starts with a local repository of its own. */
final class MavenClient {

    private final GenericContainer<?> container;
    private final String service;

    /** Takes the service of the version's image. */
    MavenClient(final Network network, final String service) {
        this.service = service;
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of(service))).withNetwork(network)
                .withCommand("sleep", "infinity");
        this.container.start();
    }

    /**
     * Validates a project that has the library as its one build extension, which Maven fetches without any plugin, with
     * nucleus's repository as the mirror of Maven Central. The environment is the build's own: a token goes there, as
     * {@code NUCLEUS_TOKEN}, and into no file.
     */
    Execution build(final String repository, final Library library, final Map<String, String> environment,
            final String option) throws IOException, InterruptedException {
        final var directory = "/work/" + UUID.randomUUID();
        final var server = Format.MAVEN.restricted().equals(repository) ? """
                <servers>
                  <server>
                    <id>nucleus</id>
                    <username>%s</username>
                    <password>${env.NUCLEUS_TOKEN}</password>
                  </server>
                </servers>""".formatted(Nucleus.USER) : "";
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
        final var command = new String[] { "timeout", "120", "mvn", "-B", "-ntp", "-s", directory + "/settings.xml",
                "-f", directory + "/pom.xml", "-Dmaven.repo.local=" + directory + "/repository", option, "validate" };
        return Execution.of(this.service, this.container,
                ExecConfig.builder().command(command).envVars(environment).build(), directory + "/repository");
    }
}
