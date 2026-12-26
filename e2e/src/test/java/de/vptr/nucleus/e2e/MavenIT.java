package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Network;

/** Real Maven of each version against nucleus, with content that the tests generate. */
class MavenIT {

    private static final List<MavenClient> CLIENTS = new ArrayList<>();

    private static Network network;
    private static Upstream upstream;
    private static Nucleus nucleus;

    @BeforeAll
    static void start() throws IOException, InterruptedException {
        network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        for (final var service : List.of("maven-3.9", "maven-3.10", "maven-4")) {
            CLIENTS.add(new MavenClient(network, service));
        }
    }

    @AfterAll
    static void stop() {
        CLIENTS.forEach(MavenClient::close);
        nucleus.close();
        upstream.close();
        network.close();
    }

    @Test
    void buildsWithAllVersionsAtOnce() throws IOException, InterruptedException, ExecutionException {
        final var dependency = new Library();
        final var library = new Library(dependency);
        final var libraries = List.of(library, dependency);
        libraries.forEach(published -> published.files().forEach(upstream::publish));

        final List<Future<MavenClient.Build>> builds;
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            builds = threads
                    .invokeAll(CLIENTS
                            .stream().<Callable<MavenClient.Build>>map(
                                    client -> () -> client.build(Behaviour.PLAIN.segment(), library, Map.of(), "-C"))
                            .toList());
        }

        for (final var future : builds) {
            final var build = future.get();
            assertEquals(0, build.exitCode(), build.output());
            for (final var published : libraries) {
                assertEquals(Optional.of(published.jarSha256()), build.sha256(published.jarPath()), build.output());
            }
        }
        final var requests = upstream.requests();
        for (final var published : libraries) {
            for (final var path : List.of(published.pomPath(), published.jarPath())) {
                final var request = "upstream:8443 /" + Behaviour.PLAIN.segment() + "/" + path;
                assertEquals(1, requests.stream().filter(request::equals).count(), request);
            }
        }
    }
}
