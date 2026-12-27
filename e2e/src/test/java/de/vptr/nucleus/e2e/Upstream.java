package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The container that runs {@link UpstreamServer}, as {@code upstream} and {@code files}, with a key and a certificate
 * made for this run.
 */
final class Upstream {

    private static final String FILES = "/srv/files/";

    private static final String RECORD = "/srv/requests.txt";

    private final GenericContainer<?> container;
    private final String certificate;

    Upstream(final Network network) throws IOException, InterruptedException {
        final var password = UUID.randomUUID().toString();
        final var directory = Files.createTempDirectory(Path.of("target"), "upstream-key");
        final var store = directory.resolve("key.p12");
        final var pem = directory.resolve("ca.pem");
        final byte[] key;
        try {
            keytool(store, password, "-genkeypair", "-keyalg", "EC", "-dname", "CN=upstream", "-ext",
                    "SAN=dns:upstream,dns:files");
            keytool(store, password, "-exportcert", "-rfc", "-file", pem.toString());
            key = Files.readAllBytes(store);
            this.certificate = Files.readString(pem, StandardCharsets.US_ASCII);
        } finally {
            Files.deleteIfExists(store);
            Files.deleteIfExists(pem);
            Files.delete(directory);
        }
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of("jre"))).withNetwork(network)
                .withNetworkAliases("upstream", "files")
                .withCopyToContainer(MountableFile.forHostPath("target/test-classes"), "/opt/upstream")
                .withCopyToContainer(Transferable.of(key), "/opt/key.p12")
                .withCommand("java", "-Djavax.net.ssl.keyStore=/opt/key.p12",
                        "-Djavax.net.ssl.keyStorePassword=" + password, "-cp", "/opt/upstream",
                        UpstreamServer.class.getName(), FILES, RECORD)
                .waitingFor(Wait.forSuccessfulCommand("bash -c ': </dev/tcp/127.0.0.1/" + UpstreamServer.PORT + "'"));
        Containers.start(this.container);
    }

    /** Puts a file at this path below every behaviour. */
    void publish(final String path, final byte[] content) {
        this.container.copyFileToContainer(Transferable.of(content), FILES + path);
    }

    /** Returns what was asked for so far: the {@code Host}, a space and the path of each request, in order. */
    List<String> requests() {
        return this.container.copyFileFromContainer(RECORD,
                in -> new String(in.readAllBytes(), StandardCharsets.ISO_8859_1).lines().toList());
    }

    /** Returns how often it was asked for a file under a behaviour, by its name {@code upstream}. */
    long asked(final Behaviour behaviour, final String path) {
        final var request = "upstream:" + UpstreamServer.PORT + " /" + behaviour.segment() + "/" + path;
        return this.requests().stream().filter(request::equals).count();
    }

    /** Returns the container's address in the network. */
    String address() {
        return this.container.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next()
                .getIpAddress();
    }

    /** Returns the server's certificate as PEM. */
    String certificate() {
        return this.certificate;
    }

    private static void keytool(final Path store, final String password, final String... arguments)
            throws IOException, InterruptedException {
        final var command =
                new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-alias",
                        "upstream", "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", password));
        command.addAll(List.of(arguments));
        final var keytool = new ProcessBuilder(command).inheritIO().start();
        if (!keytool.waitFor(1, TimeUnit.MINUTES) || keytool.exitValue() != 0) {
            throw new IllegalStateException("keytool failed");
        }
    }
}
