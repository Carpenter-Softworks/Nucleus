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
 * Maven with Tycho, in a container that stays up. Each {@link #build} has a project of its own and a copy of the
 * image's local repository, which holds Tycho and its plugins, and so nothing that another build fetched. It trusts the
 * certificate of {@link Registry}, through which it reaches nucleus's p2 repositories.
 */
final class TychoClient {

    private static final String CERTIFICATE = "/etc/registry.pem";

    private final GenericContainer<?> container;
    /** Not a secret: the store holds a certificate of this run. */
    private final String password = UUID.randomUUID().toString();

    TychoClient(final Network network, final Registry registry) throws IOException, InterruptedException {
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of("tycho"))).withNetwork(network)
                .withCopyToContainer(Transferable.of(registry.certificate()), CERTIFICATE)
                .withCommand("sleep", "infinity");
        Containers.start(this.container);
        DirectorClient.trust(this.container, this.password, "registry", CERTIFICATE);
    }

    /** Returns where a build stores a bundle of the site, below its local repository. */
    static String stored(final P2Site site) {
        final var name = site.id() + "-" + site.version() + ".jar";
        return "p2/osgi/bundle/" + site.id() + "/" + site.version() + "/" + name;
    }

    /**
     * Verifies a plugin that requires the site's bundle, which it gets from this p2 repository of nucleus, with the
     * Maven repository under {@link Behaviour#PLAIN} as the mirror of Maven Central. The directory of the result is the
     * build's local repository.
     */
    Execution build(final String repository, final P2Site site, final String... options)
            throws IOException, InterruptedException {
        final var directory = "/work/" + UUID.randomUUID();
        final var local = directory + "/repository";
        this.write(directory, site.id(),
                "https://" + Registry.ADDRESS + "/" + repository + "/" + site.directory() + "/");
        final var script = """
                local=$1 project=$2
                shift 2
                cp -r /opt/repository "$local" || exit 1
                exec timeout 120 mvn -B -ntp -s "$project/settings.xml" -f "$project/pom.xml" \
                    -Dmaven.repo.local="$local" "$@" verify
                """;
        final var command = new ArrayList<>(List.of("bash", "-c", script, "tycho", local, directory));
        command.addAll(List.of(options));
        final var trust = "-Djavax.net.ssl.trustStore=" + DirectorClient.TRUST_STORE
                + " -Djavax.net.ssl.trustStorePassword=" + this.password;
        return Execution.of("Tycho", this.container, ExecConfig.builder().command(command.toArray(String[]::new))
                .envVars(Map.of("MAVEN_OPTS", trust)).build(), local);
    }

    /** Writes the settings and the project. Maven takes the seeded files for missing unless the mirror is central. */
    private void write(final String directory, final String bundle, final String url) {
        this.copy("""
                <settings>
                  <mirrors>
                    <mirror>
                      <id>central</id>
                      <mirrorOf>central</mirrorOf>
                      <url>http://nucleus:8080/%s/</url>
                    </mirror>
                  </mirrors>
                </settings>
                """.formatted(Behaviour.PLAIN.segment()), directory + "/settings.xml");
        this.copy("""
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>probe</groupId>
                  <artifactId>probe</artifactId>
                  <version>1.0.0</version>
                  <packaging>eclipse-plugin</packaging>
                  <repositories>
                    <repository>
                      <id>nucleus</id>
                      <layout>p2</layout>
                      <url>%s</url>
                    </repository>
                  </repositories>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.eclipse.tycho</groupId>
                        <artifactId>tycho-maven-plugin</artifactId>
                        <version>5.0.4</version>
                        <extensions>true</extensions>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """.formatted(url), directory + "/pom.xml");
        this.copy("""
                Manifest-Version: 1.0
                Bundle-ManifestVersion: 2
                Bundle-SymbolicName: probe
                Bundle-Version: 1.0.0
                Require-Bundle: %s
                """.formatted(bundle), directory + "/META-INF/MANIFEST.MF");
        this.copy("bin.includes = META-INF/\n", directory + "/build.properties");
    }

    private void copy(final String content, final String file) {
        this.container.copyFileToContainer(Transferable.of(content), file);
    }
}
