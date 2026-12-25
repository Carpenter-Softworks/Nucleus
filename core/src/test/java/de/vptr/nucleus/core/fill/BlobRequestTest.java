package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.channels.AsynchronousCloseException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.store.Resource;

/** What calling a request off does to it, and to the fill it waits for. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BlobRequestTest {

    private static final byte[] CONTENT = Contents.ofLength(2 * HOLD_BACK + 1000);

    @TempDir
    private Path root;

    private static BlobRequest request(final TestCache cache, final String path, final ContentSource source) {
        return cache.fills().request(TestCache.resource(path), "client", source);
    }

    @Test
    void requestClosedBeforeItOpensDoesNothing() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var request = request(cache, "a/b.jar", upstream);
        request.close();
        request.close();
        assertThrows(AsynchronousCloseException.class, request::open);
        assertEquals(0, upstream.fetches());
        cache.assertNothingLeft();
    }

    /** Whoever joins the fill would wait for ever if the request that has to start it did not. */
    @Test
    void requestClosedAsItOpensStillStartsItsFill() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var request = request(cache, "a/b.jar", upstream);
        cache.index().afterNextFind(request::close);
        assertThrows(AsynchronousCloseException.class, request::open);
        assertEquals(0, cache.fills().pendingRequests());
        final var other = cache.request(upstream);
        upstream.send(CONTENT);
        upstream.end();
        assertArrayEquals(CONTENT, other.body());
        assertEquals(1, upstream.fetches());
        cache.assertNothingLeft();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void closingEndsTheWaitForTheFirstByte(final boolean declared) throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = declared ? new FedUpstream(CONTENT) : new FedUpstream(OptionalLong.empty());
        final var request = request(cache, "a/b.jar", upstream);
        final var opening = new Request(request::open);
        cache.awaitParked(1);
        request.close();
        opening.failure(AsynchronousCloseException.class);
        assertEquals(0, cache.fills().pendingRequests());
        upstream.send(CONTENT);
        upstream.end();
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.failures());
    }

    @Test
    void closingEndsTheReadThatWaitsForTheEnd() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var request = request(cache, "a/b.jar", upstream);
        final var reading = new Request(request::open);
        upstream.send(CONTENT);
        cache.awaitParked(1);
        request.close();
        reading.failure(AsynchronousCloseException.class);
        assertEquals(CONTENT.length - HOLD_BACK, reading.received().length);
        assertEquals(0, cache.fills().openReaders());
        request.close();
        upstream.end();
        cache.assertNothingLeft();
    }

    @Test
    void closingAfterTheEndDoesNothing() throws Exception {
        final var cache = new TestCache(this.root);
        for (var round = 0; round < 2; round++) {
            final var request = request(cache, "a/b.jar", Contents.sending(CONTENT, CONTENT));
            assertArrayEquals(CONTENT, new Request(request::open).body());
            request.close();
            request.close();
            cache.assertNothingLeft();
        }
    }

    /** The request is closed between its first byte and the reader, where no test can hold it. */
    @Test
    void closedWatcherTakesNoPlaceToRead() throws Exception {
        final var pending = new Quota("pending", 1);
        final var readers = new Quota("readers", 1);
        pending.take();
        final var watcher = new Fill(TestCache.JAR, new ReentrantLock(), new HashMap<>(), () -> {
        }, () -> 0).watch(pending, true, Optional.empty());
        watcher.close();
        assertThrows(AsynchronousCloseException.class, () -> watcher.exchange(readers));
        assertEquals(0, pending.taken());
        assertEquals(0, readers.taken());
    }

    /** Between being given up and ending, which no test can hold, the fill must already be out of the map. */
    @Test
    void givenUpFillCannotBeJoined() {
        final var joinable = new HashMap<Resource, Fill>();
        final var fill = new Fill(TestCache.JAR, new ReentrantLock(), joinable, () -> {
        }, () -> 0);
        joinable.put(TestCache.JAR, fill);
        assertTrue(fill.giveUpIfUnwatched());
        assertEquals(Map.of(), joinable);
    }

    @Test
    void fillWithoutLengthIsGivenUpOnceTheLastRequestIsClosed() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, 0));
        final var upstream = new FedUpstream(OptionalLong.empty());
        final var first = request(cache, "a/b.jar", upstream);
        final var second = request(cache, "a/b.jar", upstream);
        final var openings = List.of(new Request(first::open), new Request(second::open));
        upstream.send(CONTENT, 0, 1);
        cache.awaitParked(2);
        first.close();
        openings.getFirst().failure(AsynchronousCloseException.class);
        upstream.send(CONTENT, 1, 2);
        assertEquals(1, cache.fills().joinableFills(), "the request that is left keeps the fill going");
        second.close();
        openings.getLast().failure(AsynchronousCloseException.class);
        upstream.feed(FedUpstream.part(CONTENT, 2, 3));
        cache.assertNothingLeft();
        assertEquals(Optional.empty(), cache.index().find(TestCache.JAR.key()));
        assertEquals(List.of("Given up after 1 bytes that nobody waited for"),
                cache.failures().stream().map(Throwable::getMessage).toList());
    }
}
