package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

/**
 * The container that runs {@link UpstreamServer}, as {@code upstream}, {@code files} and {@code outside}, with a key
 * and a certificate made for this run. It is also {@code tokens}, {@code elsewhere} and {@code registry-1.docker.io}.
 */
final class Upstream {

    /** The name under which it stands in for a registry or an archive that a client asks directly, past nucleus. */
    static final String ELSEWHERE = "elsewhere";
    /** A name of the upstream that no repository of nucleus has: whoever asks it was led there by content. */
    static final String OUTSIDE = "outside";

    private static final String FILES = "/srv/files/";

    private static final String RECORD = "/srv/requests.txt";

    private final GenericContainer<?> container;
    private final String certificate;
    private final String password = UUID.randomUUID().toString();

    Upstream(final Network network) throws IOException, InterruptedException {
        final var names = new String[] { "upstream", "files", OUTSIDE, "tokens", ELSEWHERE, "registry-1.docker.io" };
        final var key = TlsKey.of(names);
        this.certificate = key.certificate();
        this.container = key.server(network, UpstreamServer.class, FILES, RECORD, this.password)
                .withNetworkAliases(names)
                .waitingFor(Wait.forSuccessfulCommand("bash -c ': </dev/tcp/127.0.0.1/" + UpstreamServer.PORT + "'"));
        Containers.start(this.container);
    }

    /** Puts a file at this path below every behaviour. */
    void publish(final String path, final byte[] content) {
        this.container.copyFileToContainer(Transferable.of(content), FILES + path);
    }

    /** Lets the rest of a file that {@link Behaviour#HELD} holds back go. */
    void release(final String path) {
        this.publish(path + UpstreamServer.RELEASED, new byte[0]);
    }

    /** Returns the password of the token service's login, made for this run. */
    String password() {
        return this.password;
    }

    /** Returns what was asked for so far: the {@code Host}, a space and the path of each request, in order. */
    List<String> requests() {
        return this.container.copyFileFromContainer(RECORD,
                in -> new String(in.readAllBytes(), StandardCharsets.ISO_8859_1).lines().toList());
    }

    /**
     * Returns the paths that were asked for under one of the container's names, such as {@code elsewhere}, in order.
     */
    List<String> requestsTo(final String name) {
        final var host = name + ":" + UpstreamServer.PORT + " ";
        return this.requests().stream().filter(line -> line.startsWith(host)).map(line -> line.substring(host.length()))
                .toList();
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

    /** Runs the action while the container is paused, so that nothing that asks it gets an answer. */
    <T> T whilePaused(final Containers.Action<T> action) throws IOException, InterruptedException {
        return Containers.whilePaused(this.container, action);
    }

    /** Returns the server's certificate as PEM. */
    String certificate() {
        return this.certificate;
    }
}
