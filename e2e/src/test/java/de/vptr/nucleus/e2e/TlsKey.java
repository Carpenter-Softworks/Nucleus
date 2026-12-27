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
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * A key and its self-signed certificate, made for this run with the host's {@code keytool}, for a server of the tests.
 */
final class TlsKey {

    private static final String KEY_STORE = "/opt/key.p12";

    private static final String CLASSES = "/opt/e2e";

    private final byte[] keyStore;
    private final String password;
    private final String certificate;

    private TlsKey(final byte[] keyStore, final String password, final String certificate) {
        this.keyStore = keyStore;
        this.password = password;
        this.certificate = certificate;
    }

    /** Returns the certificate as PEM. */
    String certificate() {
        return this.certificate;
    }

    /** Makes a key for these host names, the first of which is also the certificate's common name. */
    static TlsKey of(final String... hosts) throws IOException, InterruptedException {
        final var password = UUID.randomUUID().toString();
        final var directory = Files.createTempDirectory(Path.of("target"), "tls-key");
        final var store = directory.resolve("key.p12");
        final var pem = directory.resolve("ca.pem");
        try {
            keytool(store, password, "-genkeypair", "-keyalg", "EC", "-dname", "CN=" + hosts[0], "-ext",
                    "SAN=dns:" + String.join(",dns:", hosts));
            keytool(store, password, "-exportcert", "-rfc", "-file", pem.toString());
            return new TlsKey(Files.readAllBytes(store), password, Files.readString(pem, StandardCharsets.US_ASCII));
        } finally {
            Files.deleteIfExists(store);
            Files.deleteIfExists(pem);
            Files.delete(directory);
        }
    }

    /**
     * Returns a container of the {@code jre} image, not yet started, that runs this main class of the test classes with
     * this key in the {@code javax.net.ssl.keyStore} properties.
     */
    GenericContainer<?> server(final Network network, final Class<?> main, final String... arguments) {
        final var command = new ArrayList<>(List.of("java", "-Djavax.net.ssl.keyStore=" + KEY_STORE,
                "-Djavax.net.ssl.keyStorePassword=" + this.password, "-cp", CLASSES, main.getName()));
        command.addAll(List.of(arguments));
        return new GenericContainer<>(DockerImageName.parse(Images.of("jre"))).withNetwork(network)
                .withCopyToContainer(MountableFile.forHostPath("target/test-classes"), CLASSES)
                .withCopyToContainer(Transferable.of(this.keyStore), KEY_STORE)
                .withCommand(command.toArray(String[]::new));
    }

    private static void keytool(final Path store, final String password, final String... arguments)
            throws IOException, InterruptedException {
        final var command =
                new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-alias",
                        "server", "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", password));
        command.addAll(List.of(arguments));
        final var keytool = new ProcessBuilder(command).inheritIO().start();
        if (!keytool.waitFor(1, TimeUnit.MINUTES) || keytool.exitValue() != 0) {
            throw new IllegalStateException("keytool failed");
        }
    }
}
