package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.testcontainers.containers.Network;

/** nucleus, its upstream and several image clients in a network of their own, with what the tests of images share. */
record ImageStack<K extends Enum<K>>(Upstream upstream, Nucleus nucleus, Map<K, ImageClient> clients) {

    /** The registry of the images that a client asks the upstream for, past nucleus, unless it is set up otherwise. */
    static final String ELSEWHERE = Upstream.ELSEWHERE + ":" + UpstreamServer.PORT;

    /** Starts the client of one key, which trusts these certificates. */
    @FunctionalInterface
    interface Start<K> {

        ImageClient client(Network network, K key, String certificates);
    }

    /** Starts everything, the clients at once, since each Docker daemon takes seconds. */
    static <K extends Enum<K>> ImageStack<K> start(final List<K> keys, final Start<K> start)
            throws IOException, InterruptedException, ExecutionException {
        // As in MavenIT, Ryuk removes the containers and the network.
        final var network = IsolatedNetwork.create();
        final var upstream = new Upstream(network);
        final var nucleus = new Nucleus(network, upstream);
        final var certificates = new Registry(network).certificate() + upstream.certificate();
        final var clients = new HashMap<K, ImageClient>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var starts = new HashMap<K, Future<ImageClient>>();
            keys.forEach(key -> starts.put(key, executor.submit(() -> start.client(network, key, certificates))));
            for (final var one : starts.entrySet()) {
                clients.put(one.getKey(), one.getValue().get());
            }
        }
        return new ImageStack<>(upstream, nucleus, clients);
    }

    ImageClient client(final K key) {
        return Objects.requireNonNull(this.clients.get(key), key.name());
    }

    /** Puts an image on the upstream. */
    OciImage published(final OciImage made) {
        made.files().forEach(this.upstream::publish);
        return made;
    }

    void assertPulled(final K key, final Execution pull, final OciImage image)
            throws IOException, InterruptedException {
        assertTrue(this.client(key).pulled(pull), pull.output());
        assertTrue(this.client(key).holds(pull, image), pull.output());
    }

    /** Asserts that nucleus was asked for the image by its tag, and answered with this status alone. */
    void assertAnswered(final String path, final OciImage image, final int status) throws InterruptedException {
        final var request = " /v2/" + path + image.name() + "/manifests/" + OciImage.TAG;
        final var lines = this.nucleus.logWith(request).lines().filter(line -> line.contains(request)).toList();
        assertFalse(lines.isEmpty(), request);
        assertTrue(lines.stream().allMatch(line -> line.contains(" HTTP/1.1\" " + status + " ")), lines.toString());
    }
}
