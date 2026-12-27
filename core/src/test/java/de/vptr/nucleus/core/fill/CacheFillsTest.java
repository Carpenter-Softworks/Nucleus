package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.Resource;

/** What requests get while everything goes well upstream. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CacheFillsTest {

    private static final byte[] CONTENT = Contents.ofLength(3 * HOLD_BACK + 1000);
    private static final int RELEASED = CONTENT.length - HOLD_BACK;

    @TempDir
    private Path root;

    @Test
    void concurrentRequestsShareOneFetch() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var requests = Stream.generate(() -> cache.request(upstream)).limit(50).toList();
        TestCache.await(() -> cache.fills().pendingRequests() == 50);
        upstream.send(CONTENT);
        upstream.end();
        for (final var request : requests) {
            assertArrayEquals(CONTENT, request.body());
        }
        assertEquals(1, upstream.fetches());
        cache.assertNothingLeft();
    }

    @Test
    void contentTypeOfTheUpstreamIsStored() throws Exception {
        final var cache = new TestCache(this.root);
        final var type = Optional.of("application/java-archive");
        final ContentSource upstream = () -> new UpstreamResponse(new ByteArrayInputStream(CONTENT),
                OptionalLong.of(CONTENT.length), type, Set.of());
        assertArrayEquals(CONTENT, cache.request(upstream).body());
        assertEquals(type, cache.index().find(TestCache.JAR.key()).orElseThrow().contentType());
        cache.assertNothingLeft();
    }

    /**
     * All of the content is on disk, and in the end checked but not yet published, while the client gets no more than
     * it may. A request that may have nothing yet is still inside {@code open}.
     */
    @ParameterizedTest
    @CsvSource({ "0, true, 0", "1, true, 0", "65536, true, 0", "65537, true, 1", "200000, true, 134464",
            "200000, false, 0" })
    void lastBytesWaitForThePublication(final int length, final boolean declared, final int released) throws Exception {
        final var content = Contents.ofLength(length);
        final var cache = new TestCache(this.root);
        final var publication = new Checkpoint();
        cache.index().beforePublish(publication);
        final var upstream = declared ? new FedUpstream(content) : new FedUpstream(OptionalLong.empty());
        final var request = cache.request(upstream);
        upstream.send(content);
        cache.awaitParked(1);
        assertArrayEquals(Arrays.copyOf(content, released), request.received());
        assertEquals(released == 0 ? 1 : 0, cache.fills().pendingRequests());
        upstream.end();
        publication.awaitArrival();
        assertEquals(1, cache.fills().waitingThreads());
        assertEquals(released, request.received().length);
        publication.open();
        assertArrayEquals(content, request.body());
        assertEquals(List.of(), cache.failures());
        cache.assertNothingLeft();
    }

    @Test
    void fillOutlivesTheRequestThatStartedItAndIsNotRepeated() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        try (var reader = cache.open(upstream, () -> upstream.send(CONTENT, 0, 1))) {
            assertEquals(CONTENT.length, reader.description().length());
        }
        upstream.send(CONTENT, 1, CONTENT.length);
        upstream.end();
        cache.awaitFillsOver();
        assertArrayEquals(CONTENT, cache.request(upstream).body());
        try (var reader = cache.open(upstream)) {
            assertEquals(CONTENT.length, reader.description().length());
        }
        assertEquals(1, upstream.fetches());
        cache.assertNothingLeft();
    }

    /** The content was stored without a digest, and then somebody raised the minimum. */
    @Test
    void contentBelowRaisedMinimumIsFetchedAgain() throws Exception {
        final var cache = new TestCache(this.root);
        final var undigested = new FedUpstream(OptionalLong.of(CONTENT.length));
        final var lenient = cache.request(undigested);
        undigested.send(CONTENT);
        undigested.end();
        assertArrayEquals(CONTENT, lenient.body());
        final var strict = new Resource(TestCache.JAR.key(), Optional.empty(), Verification.VERIFIED);
        new Request(() -> cache.fills().request(strict, "client", undigested).open())
                .fillFailure(UntrustedContentException.class);
        assertEquals(2, undigested.fetches());
        for (final var upstream : List.of(Contents.sending(CONTENT, CONTENT), undigested)) {
            assertArrayEquals(CONTENT,
                    new Request(() -> cache.fills().request(strict, "client", upstream).open()).body());
        }
        assertEquals(2, undigested.fetches(), "content verified to the new minimum is stored");
        cache.assertNothingLeft();
    }

    /** A request that demands more of the content than a fill under way was started with gets a fill of its own. */
    @ParameterizedTest
    @CsvSource({ "true, VERIFIED", "false, VERIFIED", "true, UNVERIFIED" })
    void requestJoinsOnlyFillWithTheSameDemands(final boolean immutable, final Verification minimum) throws Exception {
        final var cache = new TestCache(this.root);
        final var changing = Optional.of(new Freshness(Duration.ofHours(1), Duration.ZERO, false));
        final var lenient = new Resource(TestCache.JAR.key(), changing, Verification.UNVERIFIED);
        final var undigested = new FedUpstream(OptionalLong.of(CONTENT.length));
        final var first = new Request(cache.fills().request(lenient, "client", undigested)::open);
        cache.awaitParked(1);
        // Or the fill could find the other's content stored, under the same key, and fetch nothing.
        TestCache.await(() -> undigested.fetches() == 1);
        final var other = Contents.corrupted(CONTENT);
        final var strict = new Resource(TestCache.JAR.key(), immutable ? Optional.empty() : changing, minimum);
        assertArrayEquals(other,
                new Request(cache.fills().request(strict, "client", Contents.sending(other, other))::open).body());
        undigested.send(CONTENT);
        undigested.end();
        assertArrayEquals(CONTENT, first.body());
        cache.assertNothingLeft();
    }

    @Test
    void stalledReaderDelaysNobody() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        try (var stalled = cache.open(upstream, () -> upstream.send(CONTENT))) {
            final var other = cache.request(upstream);
            upstream.end();
            assertArrayEquals(CONTENT, other.body());
            assertArrayEquals(CONTENT, new Request(() -> stalled).body());
        }
        cache.assertNothingLeft();
    }

    @Test
    void readFillsTheTargetBetweenPositionAndLimit() throws Exception {
        final var cache = new TestCache(this.root);
        try (var reader = cache.open(Contents.sending(new byte[] { 1, 2, 3, 4, 5 }, new byte[] { 1, 2, 3, 4, 5 }))) {
            final var target = ByteBuffer.wrap(new byte[6]).position(2).limit(4);
            assertEquals(2, reader.read(target));
            assertEquals(4, target.position());
            assertEquals(0, reader.read(target));
            assertEquals(3, reader.read(target.clear().position(3)));
            assertArrayEquals(new byte[] { 0, 0, 1, 3, 4, 5 }, target.array());
            assertEquals(-1, reader.read(target.clear()));
        }
        cache.assertNothingLeft();
    }

    @Test
    void interruptedReaderAffectsNobodyElse() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var parked = cache.request(upstream);
        final var other = cache.request(upstream);
        upstream.send(CONTENT);
        cache.awaitParked(2);
        parked.interrupt();
        parked.failure(InterruptedIOException.class);
        try (var reading = cache.open(upstream)) {
            Thread.currentThread().interrupt();
            assertThrows(ClosedByInterruptException.class, () -> reading.read(ByteBuffer.allocate(1)));
            assertTrue(Thread.interrupted());
        }
        upstream.end();
        assertArrayEquals(CONTENT, other.body());
        cache.assertNothingLeft();
    }

    @Test
    void requestInterruptedBeforeItsFirstByteStaysInterrupted() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var other = cache.request(upstream);
        cache.awaitParked(1);
        Thread.currentThread().interrupt();
        assertThrows(InterruptedIOException.class, () -> cache.open(upstream));
        assertTrue(Thread.interrupted());
        assertEquals(1, cache.fills().pendingRequests());
        upstream.send(CONTENT);
        upstream.end();
        assertArrayEquals(CONTENT, other.body());
        cache.assertNothingLeft();
    }

    @Test
    void closingEndsTheReadThatWaitsInAnotherThread() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var reader = cache.open(upstream, () -> upstream.send(CONTENT));
        final var reading = new Request(() -> reader);
        cache.awaitParked(1);
        reader.close();
        reading.failure(AsynchronousCloseException.class);
        assertEquals(RELEASED, reading.received().length);
        assertEquals(0, cache.fills().openReaders());
        final var unread = cache.open(upstream);
        unread.close();
        assertThrows(ClosedChannelException.class, () -> unread.read(ByteBuffer.allocate(1)));
        upstream.end();
        cache.awaitFillsOver();
        assertEquals(List.of(), cache.failures());
        cache.assertNothingLeft();
    }

    /**
     * Someone cuts off the file once the later reader has found it, and before either reader reads that far: neither
     * takes that for the end.
     */
    @Test
    void damagedFileDoesNotEndNormally() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        cache.index().afterPublish(() -> truncate(cache));
        final var early = cache.request(upstream);
        upstream.send(CONTENT);
        cache.awaitParked(1);
        upstream.end();
        early.failure(EOFException.class);
        // Whole again, so that the later request finds it.
        Files.write(cache.filesIn("blobs").getFirst(), CONTENT);
        final var reader = cache.open(upstream);
        truncate(cache);
        final var late = new Request(() -> reader).failure(EOFException.class);
        assertEquals("The file has no byte at " + RELEASED + " of " + CONTENT.length, late.getMessage());
        cache.assertNothingLeft();
    }

    private static void truncate(final TestCache cache) throws IOException {
        try (var file = FileChannel.open(cache.filesIn("blobs").getFirst(), StandardOpenOption.WRITE)) {
            file.truncate(RELEASED);
        }
    }

    /**
     * Content evicted after it was found in the store, or after this request's own fill published it. There is one
     * place to wait and one to read, so the second attempt needs what the first one held.
     */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void contentEvictedBeforeItIsOpenedIsFetchedAgain(final boolean stored) throws Exception {
        final var content = Contents.ofLength(1000);
        final var cache = new TestCache(this.root, TestCache.limits(1, 1, 1, Long.MAX_VALUE));
        final var fetches = new AtomicInteger();
        final var upstream = counting(content, fetches);
        final var evicted = new AtomicBoolean();
        final Runnable evictOnce = () -> {
            if (!evicted.getAndSet(true)) {
                evict(cache);
            }
        };
        final Request request;
        if (stored) {
            assertArrayEquals(content, cache.request(upstream).body());
            cache.awaitFillsOver();
            // Where a request hears of its watcher, it has found the content and not yet opened it.
            request = new Request(() -> cache.fills().serve(TestCache.JAR, "client", upstream,
                    watcher -> evictOnce.run(), () -> false));
        } else {
            cache.index().afterPublish(evictOnce::run);
            request = cache.request(upstream);
        }
        assertArrayEquals(content, request.body());
        assertEquals(2, fetches.get());
        assertEquals(List.of(), cache.failures());
        cache.assertNothingLeft();
    }

    @Test
    void requestCalledOffDuringTheFirstAttemptGetsNoSecond() throws Exception {
        final var content = Contents.ofLength(1000);
        final var cache = new TestCache(this.root);
        final var fetches = new AtomicInteger();
        final var upstream = counting(content, fetches);
        assertArrayEquals(content, cache.request(upstream).body());
        cache.awaitFillsOver();
        assertThrows(AsynchronousCloseException.class,
                () -> cache.fills().serve(TestCache.JAR, "client", upstream, watcher -> evict(cache), () -> true));
        assertEquals(1, fetches.get());
        cache.assertNothingLeft();
    }

    @Test
    void contentEvictedBeforeBothOpeningsIsBusy() throws Exception {
        final var cache = new TestCache(this.root);
        final var fetches = new AtomicInteger();
        cache.index().afterPublish(() -> Files.delete(cache.filesIn("blobs").getFirst()));
        final var refusal = cache.request(counting(new byte[1], fetches)).failure(FillException.class);
        assertEquals(Reason.BUSY, refusal.reason());
        assertInstanceOf(NoSuchFileException.class, refusal.getCause());
        assertEquals(2, fetches.get());
        assertEquals(List.of(refusal), cache.failures());
        cache.assertNothingLeft();
    }

    @Test
    void storedContentIsServedWithoutFill() throws Exception {
        final var cache = new TestCache(this.root);
        final var fetches = new AtomicInteger();
        assertArrayEquals(CONTENT, cache.request(counting(CONTENT, fetches)).body());
        cache.awaitFillsOver();
        final var request = stored(cache);
        assertArrayEquals(CONTENT, new Request(request::open).body());
        final var description = stored(cache).describe();
        assertEquals(CONTENT.length, description.length());
        assertEquals(Optional.of(Contents.sha256(CONTENT)), description.sha256());
        assertEquals(1, fetches.get());
        assertEquals(List.of(), cache.failures());
        cache.assertNothingLeft();
    }

    @Test
    void nothingIsStoredForMissingContent() throws Exception {
        final var cache = new TestCache(this.root);
        assertEquals(Optional.empty(), cache.fills().stored(TestCache.JAR));
        assertEquals(0, cache.fills().joinableFills());
        assertEquals(List.of(), cache.failures());
        cache.assertNothingLeft();
    }

    @Test
    void contentThatIsNoLongerCurrentIsNotOfferedAsStored() throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, Stored.INDEX, Duration.ZERO);
        assertTrue(cache.fills().stored(Stored.INDEX).isPresent());
        cache.index().age(Stored.INDEX.key(), Stored.STALE);
        assertEquals(Optional.empty(), cache.fills().stored(Stored.INDEX));
        cache.assertNothingLeft();
    }

    /** A fill of the resource is under way by then, which the request must not join. */
    @Test
    void storedContentEvictedBeforeItIsOpenedIsBusy() throws Exception {
        final var cache = new TestCache(this.root);
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        cache.awaitFillsOver();
        final var request = stored(cache);
        evict(cache);
        final var upstream = new FedUpstream(CONTENT);
        final var other = cache.request(upstream);
        cache.awaitParked(1);
        final var refusal = assertThrows(FillException.class, request::open);
        assertEquals(Reason.BUSY, refusal.reason());
        assertInstanceOf(NoSuchFileException.class, refusal.getCause());
        assertEquals(List.of(refusal), cache.failures());
        assertEquals(1, cache.fills().pendingRequests());
        assertEquals(0, cache.fills().openReaders());
        upstream.send(CONTENT);
        upstream.end();
        assertArrayEquals(CONTENT, other.body());
        cache.assertNothingLeft();
    }

    @Test
    void storedContentThatDenyRuleNamesIsRefused() throws Exception {
        final var cache = new TestCache(this.root);
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        cache.awaitFillsOver();
        final var denying = cache.restartedWith(new DenyRules(Set.of(Contents.sha256(CONTENT)), Map.of()));
        final var refusal = assertThrows(FillException.class, () -> denying.fills().stored(TestCache.JAR));
        assertEquals(Reason.DENIED, refusal.reason());
        assertEquals(List.of(refusal), denying.failures());
        denying.assertNothingLeft();
    }

    @Test
    void deniedCopyOfContentThatCanChangeIsNotOfferedAsStored() throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, Stored.INDEX, Duration.ZERO);
        final var denying = cache.restartedWith(new DenyRules(Set.of(Contents.sha256(Stored.OLD)), Map.of()));
        assertEquals(Optional.empty(), denying.fills().stored(Stored.INDEX));
        assertEquals(List.of(), denying.failures());
        denying.assertNothingLeft();
    }

    @Test
    void storedContentNeedsPlaceForItsReader() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(9, 99, 1, Long.MAX_VALUE));
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        cache.awaitFillsOver();
        try (var reading = stored(cache).open()) {
            assertEquals(CONTENT.length, reading.description().length());
            final var request = stored(cache);
            assertEquals(Reason.BUSY, assertThrows(FillException.class, request::open).reason());
        }
        assertEquals(List.of(), cache.failures());
        cache.assertNothingLeft();
    }

    @Test
    void storedRequestThatWasCalledOffServesNothing() throws Exception {
        final var cache = new TestCache(this.root);
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        cache.awaitFillsOver();
        final var opened = stored(cache);
        opened.close();
        assertThrows(AsynchronousCloseException.class, opened::open);
        final var described = stored(cache);
        described.close();
        assertThrows(AsynchronousCloseException.class, described::describe);
        assertEquals(List.of(), cache.failures());
        cache.assertNothingLeft();
    }

    private static BlobRequest stored(final TestCache cache) throws IOException {
        return cache.fills().stored(TestCache.JAR).orElseThrow();
    }

    private static ContentSource counting(final byte[] content, final AtomicInteger fetches) {
        return () -> {
            fetches.incrementAndGet();
            return Contents.sending(content, content).fetch();
        };
    }

    /** Takes the one stored content away, entry first. */
    private static void evict(final TestCache cache) {
        cache.index().evict(TestCache.JAR.key());
        try {
            Files.delete(cache.filesIn("blobs").getFirst());
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void unreadableIndexIsAnError() throws Exception {
        final var cache = new TestCache(this.root);
        final var cause = new IOException("connection refused");
        cache.index().afterNextFind(() -> {
            throw cause;
        });
        assertEquals(cause, assertThrows(IOException.class, () -> cache.open(new FedUpstream(CONTENT))));
        cache.assertNothingLeft();
    }
}
