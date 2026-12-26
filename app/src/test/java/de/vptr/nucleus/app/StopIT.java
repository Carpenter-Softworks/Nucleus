package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import de.vptr.nucleus.app.fill.WireClient;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;

/**
 * A SIGTERM to the packaged application while a download runs. Only here is Quarkus's stop the real one. The profile is
 * this class's own, since the test ends the process.
 */
@QuarkusIntegrationTest
@TestProfile(StopIT.Stopped.class)
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StopIT {

    private static final int SIZE = 256 * 1024;

    @SuppressWarnings("NullAway.Init") // Set by the test resource, see RepositoryUpstream.inject.
    RepositoryUpstream upstream;

    @TestHTTPResource("/")
    URL url;

    @Test
    void breaksDownloadOffAndExits() throws IOException, InterruptedException, ExecutionException, TimeoutException {
        final var file = RepositoryUpstream.artifact();
        final var stalled = new CountDownLatch(1);
        this.upstream.publishArtifact("one", file, new byte[SIZE]);
        this.upstream.answer("/one/" + file, exchange -> {
            exchange.sendResponseHeaders(200, SIZE);
            exchange.getResponseBody().write(new byte[SIZE / 2]);
            exchange.getResponseBody().flush();
            try {
                stalled.await();
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        final var staging = this.upstream.store().resolve("staging");
        final var application = application();
        try (var client = new WireClient(this.url.getPort())) {
            client.request("GET", "/maven/" + file);
            assertEquals(Integer.toString(SIZE), client.head().headers().get("content-length"));
            // All that the upstream sent: the fill has written it then and waits in a read, where the stop meets it.
            assertEquals(SIZE / 2, client.receive(SIZE / 2).body().length());
            assertNotEquals(List.of(), list(staging));

            assertTrue(application.destroy());
            application.onExit().get(8, TimeUnit.SECONDS);

            final var response = client.untilClosed();
            assertTrue(response.body().length() < SIZE, "the download is complete");
        } finally {
            stalled.countDown();
        }
        assertEquals(List.of(), list(staging));
        final var lines = Files.readAllLines(Stopped.LOG).stream().filter(line -> line.contains(file)).toList();
        assertTrue(lines.stream().anyMatch(line -> line.contains("No content: InterruptedIOException")),
                lines::toString);
    }

    /** The process that Quarkus's launcher started. */
    private static ProcessHandle application() {
        return ProcessHandle.current().children().filter(child -> child.info().arguments().stream()
                .flatMap(Arrays::stream).anyMatch(argument -> argument.endsWith("quarkus-run.jar"))).findAny()
                .orElseThrow();
    }

    private static List<Path> list(final Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.toList();
        }
    }

    /** A log file of its own, which the launcher also needs to learn the port, see {@code LoopbackHostIT}. */
    @SuppressWarnings("PMD.PublicMemberInNonPublicType") // Quarkus needs its public constructor
    public static class Stopped implements QuarkusTestProfile {

        static final Path LOG = Path.of(System.getProperty("user.dir"), "target", "stop-it.log");

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.http.host", InetAddress.getLoopbackAddress().getHostAddress(),
                    "quarkus.log.file.enabled", "true", "quarkus.log.file.path", LOG.toString());
        }
    }
}
