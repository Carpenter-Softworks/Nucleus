package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Real container clients against nucleus, with images that the tests generate. */
class OciIT {

    private static final Map<ImageClient.Kind, ImageClient> CLIENTS = new EnumMap<>(ImageClient.Kind.class);

    private static Upstream upstream;

    @BeforeAll
    static void start() throws IOException, InterruptedException, ExecutionException {
        // As in MavenIT, Ryuk removes the containers and the network.
        final var network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        new Nucleus(network, upstream);
        final var certificates = new Registry(network).certificate() + upstream.certificate();
        // At once: each Docker daemon takes seconds.
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var started = new ArrayList<Future<ImageClient>>();
            for (final var kind : ImageClient.Kind.values()) {
                started.add(executor.submit(() -> new ImageClient(network, kind, certificates)));
            }
            var next = 0;
            for (final var kind : ImageClient.Kind.values()) {
                CLIENTS.put(kind, started.get(next++).get());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ImageClient.Kind.class)
    void pullsByTagAndByDigest(final ImageClient.Kind kind) throws IOException, InterruptedException {
        final var image = published(OciImage.of());
        final var name = Registry.IMAGES + "/" + Nucleus.oci(Behaviour.PLAIN) + "/" + image.name();

        for (final var reference : List.of(name + ":" + OciImage.TAG, name + "@" + image.indexDigest())) {
            final var pull = client(kind).pull(reference, Optional.empty());

            assertTrue(client(kind).pulled(pull), pull.output());
            assertTrue(client(kind).holds(pull, image), pull.output());
        }
        assertEquals(1, upstream.asked(Behaviour.PLAIN, image.layerPath()), kind.name());
    }

    @Test
    void clientsHaveNoExtraRights() {
        CLIENTS.forEach((kind, client) -> {
            final var host = client.container().getContainerInfo().getHostConfig();
            assertNotEquals(true, host.getPrivileged(), kind.name());
            assertEquals(0, Objects.requireNonNullElse(host.getCapAdd(), new Object[0]).length, kind.name());
            assertEquals(0, Objects.requireNonNullElse(host.getDevices(), new Object[0]).length, kind.name());
            assertEquals(List.of(), Objects.requireNonNullElse(host.getSecurityOpts(), List.of()), kind.name());
        });
    }

    private static ImageClient client(final ImageClient.Kind kind) {
        return Objects.requireNonNull(CLIENTS.get(kind), kind.name());
    }

    private static OciImage published(final OciImage made) {
        made.files().forEach(upstream::publish);
        return made;
    }
}
