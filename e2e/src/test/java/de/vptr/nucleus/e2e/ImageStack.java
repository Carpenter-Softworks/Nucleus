package de.vptr.nucleus.e2e;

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
}
