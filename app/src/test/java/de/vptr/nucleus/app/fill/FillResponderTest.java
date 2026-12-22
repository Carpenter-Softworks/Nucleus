package de.vptr.nucleus.app.fill;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.store.JdbcCacheIndex;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.fill.FillListener;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;

/**
 * What clients get on the wire, and what stays behind on the server. Unless a test says otherwise there is room for one
 * reader, so one that is left open fails the next request.
 */
@QuarkusTest
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FillResponderTest {

    private static final int REPETITIONS = 20;
    private static final byte[] LARGE = randomBytes(1 << 20);
    private static final byte[] SMALL = randomBytes(1024);
    private static final String BAD_GATEWAY = "HTTP/1.1 502 Bad Gateway\r\ncontent-length: 0\r\n\r\n";
    private static final String UNAVAILABLE =
            "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 30\r\ncontent-length: 0\r\n\r\n";

    @Inject
    CacheIndex index;

    @Inject
    FillEndpoint endpoint;

    @TestHTTPResource("/fills/")
    URL url;

    @TempDir
    Path root;

    private final BlockingQueue<Handling> handlings = new LinkedBlockingQueue<>();
    private CacheFills fills;
    private LogCapture log;

    /** A request on the server. Its thread ends when Quarkus is done with it too. */
    private record Handling(HttpServerRequest request, Thread thread, Context eventLoop) {
    }

    /** What an upstream can do wrong after it declared the content. */
    enum Fault {
        CORRUPT, TRUNCATED, OVERLONG;

        PausedUpstream upstream(final byte[] content) {
            final var sent = Arrays.copyOf(content, content.length + switch (this) {
                case CORRUPT -> 0;
                case TRUNCATED -> -1;
                case OVERLONG -> 1;
            });
            sent[sent.length - 1]++;
            return new PausedUpstream(content, sent);
        }
    }

    @BeforeEach
    void open() throws IOException {
        this.fills = this.fills(this.index, 9, 1);
        this.log = new LogCapture();
    }

    @AfterEach
    void close() {
        this.endpoint.clear();
        this.log.close();
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void refusedContentIsCutOff(final Fault fault) throws Exception {
        for (var i = 0; i < REPETITIONS; i++) {
            final var upstream = fault.upstream(LARGE);
            try (var client = this.connect()) {
                client.get(this.serve(this.fills, upstream));
                client.head();
                upstream.resume();
                assertCutOff(LARGE, client.untilClosed());
            }
            this.awaitHandled();
        }
        this.assertLogged(REPETITIONS);
    }

    /** Its response would be taken for the bytes that are missing. */
    @Test
    void requestBehindOneCutOffIsNotAnswered() throws Exception {
        final var next = this.url.getPath() + "next";
        this.endpoint.handle("next", request -> request.response().end("next"));
        for (var i = 0; i < REPETITIONS; i++) {
            final var upstream = Fault.CORRUPT.upstream(LARGE);
            try (var client = this.connect()) {
                client.get(this.serve(this.fills, upstream), next);
                client.head();
                upstream.resume();
                assertCutOff(LARGE, client.untilClosed());
            }
            this.awaitHandled();
        }
        this.assertLogged(REPETITIONS);
    }

    @Test
    void contentRefusedBeforeTheResponseBeganGivesBadGateway() throws Exception {
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, Fault.CORRUPT.upstream(SMALL).resume()));
            assertEquals(BAD_GATEWAY, client.response().raw());
            client.get(this.serve(this.fills, new PausedUpstream(SMALL).resume()));
            assertComplete(SMALL, client.response());
        }
        this.assertLogged(1);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 1 << 20 })
    void goodContentIsCompleteAndLeavesTheConnectionUsable(final int length) throws Exception {
        final var content = randomBytes(length);
        final var upstream = new PausedUpstream(content).resume();
        final var path = this.serve(this.fills, upstream);
        try (var client = this.connect()) {
            for (var i = 0; i < 2; i++) {
                client.get(path);
                assertComplete(content, client.response());
                this.awaitHandled();
            }
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
    }

    /** A fill that finds no place has failed, which is logged. A request that finds none is only told to come again. */
    @ParameterizedTest
    @CsvSource({ "1, 9, 1", "9, 1, 0" })
    void reachedLimitIsUnavailable(final int places, final int readers, final int logged) throws Exception {
        final var limited = this.fills(this.index, places, readers);
        final var upstream = new PausedUpstream(LARGE);
        final var refused = this.serve(limited, new PausedUpstream(SMALL).resume());
        try (var first = this.connect(); var second = this.connect()) {
            first.get(this.serve(limited, upstream));
            first.head();
            second.get(refused);
            assertEquals(UNAVAILABLE, second.response().raw());
            upstream.resume();
            assertComplete(LARGE, first.rest());
            this.awaitHandled();
            this.awaitHandled();
            second.get(refused);
            assertComplete(SMALL, second.response());
        }
        this.assertLogged(logged);
    }

    @Test
    void unreadableIndexGivesBadGatewayAndIsLoggedOnce() throws Exception {
        final var closed = AgroalDataSource
                .from(new AgroalDataSourceConfigurationSupplier().connectionPoolConfiguration(pool -> pool.maxSize(1)
                        .connectionFactoryConfiguration(database -> database.jdbcUrl("jdbc:postgresql:"))));
        closed.close();
        final var upstream = new PausedUpstream(SMALL);
        try (var client = this.connect()) {
            client.get(this.serve(this.fills(new JdbcCacheIndex(closed), 9, 9), upstream));
            assertEquals(BAD_GATEWAY, client.response().raw());
        }
        assertEquals(0, upstream.fetches());
        this.assertLogged(1);
    }

    @Test
    void damagedFileIsCutOffAndLoggedOnce() throws Exception {
        final var path = this.serve(this.fills, new PausedUpstream(LARGE).resume());
        this.publishDamaged(path);
        try (var client = this.connect()) {
            client.get(path);
            client.head();
            assertCutOff(LARGE, client.untilClosed());
        }
        this.assertLogged(1);
    }

    /** Quarkus can end the response as soon as it has the thread back, so the connection must be closed by then. */
    @Test
    void keepsTheThreadUntilTheConnectionIsClosed() throws Exception {
        final var resource = resource();
        final var upstream = new PausedUpstream(LARGE).resume();
        this.publishDamaged(this.serve(this.fills, resource, upstream, new FillLog()));
        final var closing = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        // The responder reports the damage on its own thread, just before it closes the connection.
        final var path = this.serve(this.fills, resource, upstream, (key, cause) -> {
            final var blocked = new CountDownLatch(1);
            Vertx.currentContext().runOnContext(nothing -> {
                blocked.countDown();
                await(release);
            });
            await(blocked);
            closing.countDown();
        });
        try (var client = this.connect()) {
            client.get(path);
            client.head();
            closing.await();
            final var thread = this.handlings.take().thread();
            await(() -> thread.getState() == Thread.State.WAITING || !thread.isAlive());
            final var kept = thread.isAlive();
            release.countDown();
            assertTrue(kept);
            assertCutOff(LARGE, client.untilClosed());
        }
    }

    /** The defect here is the caller's, which began the response itself. */
    @Test
    void defectCutsTheResponseOffAndClosesTheReader() throws Exception {
        final var responder = new FillResponder(new FillLog());
        final var upstream = new PausedUpstream(SMALL).resume();
        try (var client = this.connect()) {
            client.get(this.handle(request -> {
                join(request.response().putHeader("Content-Length", "9").write("begun"));
                responder.send(request, this.fills, resource(), "client", upstream);
            }));
            client.head();
            client.untilClosed().assertCutOff();
        }
        this.awaitHandled();
        try (var client = this.connect()) {
            client.get(this.serve(this.fills, new PausedUpstream(SMALL).resume()));
            assertComplete(SMALL, client.response());
        }
    }

    @Test
    void contentIsPublishedAlthoughItsClientLeft() throws Exception {
        final var upstream = new PausedUpstream(LARGE);
        final var path = this.serve(this.fills, upstream);
        try (var leaving = this.connect()) {
            leaving.get(path);
            leaving.head();
        }
        upstream.resume();
        this.awaitHandled();
        try (var client = this.connect()) {
            client.get(path);
            assertComplete(LARGE, client.response());
        }
        assertEquals(1, upstream.fetches());
        this.assertLogged(0);
    }

    @Test
    void clientThatStoppedReadingFreesItsPlaceWhenItLeaves() throws Exception {
        final var content = randomBytes(16 << 20);
        final var path = this.serve(this.fills, new PausedUpstream(content).resume());
        final Handling stalled;
        try (var client = this.connect()) {
            client.get(path);
            client.head();
            stalled = this.handlings.take();
            await(() -> takesNoMore(stalled));
            assertTrue(stalled.thread().isAlive());
        }
        stalled.thread().join();
        assertTrue(stalled.request().response().bytesWritten() < content.length);
        try (var client = this.connect()) {
            client.get(path);
            assertComplete(content, client.response());
        }
        this.assertLogged(0);
    }

    private static byte[] randomBytes(final int length) {
        final var bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        return bytes;
    }

    private static Resource resource() {
        return new Resource(new ResourceKey(UUID.randomUUID().toString(), "upstream", "path"), true,
                Verification.VERIFIED);
    }

    private static void await(final BooleanSupplier condition) {
        while (!condition.getAsBoolean()) {
            Thread.onSpinWait();
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void join(final Future<Void> operation) {
        operation.toCompletionStage().toCompletableFuture().join();
    }

    /** Whether the kernel refuses to take more bytes. Only the event loop can tell, between two attempts to write. */
    private static boolean takesNoMore(final Handling handling) {
        final var full = new CompletableFuture<Boolean>();
        handling.eventLoop().runOnContext(nothing -> full.complete(handling.request().response().writeQueueFull()));
        return full.join();
    }

    private static void assertComplete(final byte[] content, final Capture response) {
        final var head = "HTTP/1.1 200 OK\r\nContent-Length: " + content.length + "\r\n\r\n";
        assertTrue(response.raw().startsWith(head));
        assertArrayEquals(content, response.body().getBytes(StandardCharsets.ISO_8859_1));
    }

    /** Checks also that nothing but content followed the head. */
    private static void assertCutOff(final byte[] content, final Capture response) {
        response.assertCutOff();
        final var body = response.body().getBytes(StandardCharsets.ISO_8859_1);
        assertArrayEquals(Arrays.copyOf(content, body.length), body);
    }

    /**
     * Checks, once the server is done with every request, that so many failures were logged, a line each, and no more.
     */
    private void assertLogged(final int failures) throws InterruptedException {
        while (!this.handlings.isEmpty()) {
            this.awaitHandled();
        }
        await(() -> this.log.entries().size() >= failures);
        assertEquals(failures, this.log.entries().size(), () -> this.log.entries().toString());
        assertTrue(this.log.entries().stream()
                .allMatch(entry -> entry.startsWith("WARN No content for ResourceKey[") && entry.lines().count() == 1));
    }

    private CacheFills fills(final CacheIndex cacheIndex, final int places, final int readers) throws IOException {
        return new CacheFills(BlobStore.open(this.root, cacheIndex),
                new FillLimits(places, places, places, 9, readers, Duration.ZERO, Duration.ofHours(1), Long.MAX_VALUE),
                new FillLog(), Thread::startVirtualThread);
    }

    private WireClient connect() throws IOException {
        return new WireClient(this.url.getPort());
    }

    /** Lets something handle requests, and returns the path to request. */
    private String handle(final Consumer<HttpServerRequest> handler) {
        final var name = UUID.randomUUID().toString();
        this.endpoint.handle(name, request -> {
            this.handlings.add(new Handling(request, Thread.currentThread(), Vertx.currentContext()));
            handler.accept(request);
        });
        return this.url.getPath() + name;
    }

    private String serve(final CacheFills cache, final Resource resource, final PausedUpstream upstream,
            final FillListener listener) {
        return this.handle(request -> new FillResponder(listener).send(request, cache, resource, "client", upstream));
    }

    /** Serves a new resource. */
    private String serve(final CacheFills cache, final PausedUpstream upstream) {
        return this.serve(cache, resource(), upstream, new FillLog());
    }

    /** Waits until the server is done with the oldest request not awaited yet. */
    private void awaitHandled() throws InterruptedException {
        this.handlings.take().thread().join();
    }

    /** Gets the content once, and then takes most of it away from the published file. */
    private void publishDamaged(final String path) throws Exception {
        try (var client = this.connect()) {
            client.get(path);
            client.response();
        }
        this.awaitHandled();
        try (var files = Files.walk(this.root.resolve("blobs"))) {
            try (var file = FileChannel.open(files.filter(Files::isRegularFile).findFirst().orElseThrow(),
                    StandardOpenOption.WRITE)) {
                file.truncate(100_000);
            }
        }
    }
}
