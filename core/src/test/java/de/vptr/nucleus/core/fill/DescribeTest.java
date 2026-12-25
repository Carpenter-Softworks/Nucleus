package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.Resource;

/** What a request for a description gets and does to the fill. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DescribeTest {

    private static final byte[] CONTENT = Contents.ofLength(2 * HOLD_BACK + 1000);
    private static final Optional<String> TYPE = Optional.of("application/java-archive");
    private static final ContentSource UNUSED = () -> {
        throw new IOException("There must be no fetch");
    };

    @TempDir
    private Path root;

    private static BlobRequest request(final TestCache cache, final ContentSource source) {
        return cache.fills().request(TestCache.JAR, "client", source);
    }

    private static FutureTask<Description> describing(final BlobRequest request) {
        final var description = new FutureTask<>(request::describe);
        Thread.ofVirtual().start(description);
        return description;
    }

    /** The same upstream, which gives a content type. */
    private static ContentSource typed(final ContentSource source) {
        return () -> {
            final var response = source.fetch();
            return new UpstreamResponse(response.body(), response.length(), TYPE, response.advertised());
        };
    }

    /** The same upstream, which does not answer before the checkpoint is opened. */
    private static ContentSource held(final ContentSource source, final Checkpoint answering) {
        return () -> {
            answering.run();
            return source.fetch();
        };
    }

    private static Description verified(final byte[] content, final Optional<String> type) {
        return new Description(content.length, type, Optional.of(Contents.sha256(content)));
    }

    private static Description unverified(final byte[] content, final Optional<String> type) {
        return new Description(content.length, type, Optional.empty());
    }

    private static void assertNothingStored(final TestCache cache) throws IOException {
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.filesIn(""));
        assertEquals(Optional.empty(), cache.index().find(TestCache.JAR.key()));
        assertEquals(List.of(), cache.failures());
    }

    @Test
    void largeContentIsDescribedWithoutReadingIt() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        // A fill that read the body would fail, and report that.
        upstream.feedAhead((buffer, offset) -> {
            throw new IOException("the body was read");
        });
        final var closed = new Checkpoint();
        closed.open();
        upstream.onClose(closed);
        assertEquals(unverified(CONTENT, TYPE), request(cache, typed(upstream)).describe());
        closed.awaitArrival();
        assertNothingStored(cache);
    }

    /** Up to 64 KiB the description waits for the publication, and above that it does not. */
    @ParameterizedTest
    @CsvSource({ "0, true", "65536, true", "65537, false" })
    void smallContentIsDescribedOnceVerified(final int length, final boolean small) throws Exception {
        final var content = Contents.ofLength(length);
        final var cache = new TestCache(this.root);
        final var publication = new Checkpoint();
        cache.index().beforePublish(publication);
        final var description = describing(request(cache, typed(Contents.sending(content, content))));
        if (small) {
            publication.awaitArrival();
            cache.awaitParked(1);
            assertFalse(description.isDone());
            publication.open();
            assertEquals(verified(content, TYPE), description.get());
            cache.assertNothingLeft();
            assertTrue(cache.index().find(TestCache.JAR.key()).isPresent());
        } else {
            assertEquals(unverified(content, TYPE), description.get());
            assertNothingStored(cache);
        }
    }

    @Test
    void contentWithoutLengthIsDescribedOnceVerified() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(OptionalLong.empty(), Contents.sha256(CONTENT));
        final var description = describing(request(cache, upstream));
        upstream.send(CONTENT);
        cache.awaitParked(1);
        assertEquals(1, cache.fills().pendingRequests());
        assertFalse(description.isDone());
        upstream.end();
        assertEquals(verified(CONTENT, Optional.empty()), description.get());
        cache.assertNothingLeft();
    }

    @Test
    void storedContentIsDescribedWithoutPlaceToRead() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 1, 1, Long.MAX_VALUE));
        assertArrayEquals(CONTENT, cache.request(typed(Contents.sending(CONTENT, CONTENT))).body());
        cache.awaitFillsOver();
        try (var holder = cache.open(UNUSED)) {
            assertEquals(verified(CONTENT, TYPE), holder.description());
            // Opening the file would fail, unless the test runs as root. It has to exist, or it counts as not stored.
            Files.setPosixFilePermissions(cache.filesIn("blobs").getFirst(), Set.of());
            assertEquals(verified(CONTENT, TYPE), request(cache, UNUSED).describe());
            assertEquals(1, cache.fills().openReaders());
            assertEquals(0, cache.fills().pendingRequests());
        }
        cache.assertNothingLeft();
    }

    /** The upstream sends its head and then nothing, so only the head can end the wait. */
    @Test
    void descriptionJoinsTheFillUnderWay() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var answering = new Checkpoint();
        final var reading = cache.request(held(typed(upstream), answering));
        cache.awaitParked(1);
        final var description = describing(request(cache, UNUSED));
        cache.awaitParked(2);
        answering.open();
        assertEquals(unverified(CONTENT, TYPE), description.get());
        upstream.send(CONTENT);
        upstream.end();
        assertArrayEquals(CONTENT, reading.body());
        assertEquals(1, upstream.fetches());
        cache.assertNothingLeft();
    }

    /** The upstream declares no length, so the head cannot end the fill, and the next chunk does. */
    @Test
    void fillThatEveryDescriptionLeftEndsAtTheNextChunk() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(OptionalLong.empty(), Contents.sha256(CONTENT));
        final var closed = new Checkpoint();
        closed.open();
        upstream.onClose(closed);
        final var request = request(cache, upstream);
        final var description = describing(request);
        upstream.send(CONTENT, 0, 1);
        cache.awaitParked(1);
        request.close();
        final var failure = assertThrows(ExecutionException.class, description::get);
        assertInstanceOf(AsynchronousCloseException.class, failure.getCause());
        upstream.feedAhead(FedUpstream.part(CONTENT, 1, 2));
        // Only a fill that goes on reads this, and then fails over the digest, which is reported.
        upstream.feedAhead((buffer, offset) -> -1);
        closed.awaitArrival();
        assertNothingStored(cache);
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        assertEquals(1, upstream.fetches());
        cache.assertNothingLeft();
    }

    @Test
    void fillGoesOnWhileOneDescriptionStillWaits() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(OptionalLong.empty(), Contents.sha256(CONTENT));
        final var leaving = request(cache, upstream);
        final var left = describing(leaving);
        cache.awaitParked(1);
        final var description = describing(request(cache, UNUSED));
        cache.awaitParked(2);
        leaving.close();
        assertThrows(ExecutionException.class, left::get);
        upstream.send(CONTENT);
        upstream.end();
        assertEquals(verified(CONTENT, Optional.empty()), description.get());
        cache.assertNothingLeft();
    }

    /** As without any description, the fill goes on for {@link FillLimits#unwatchedBytes}. */
    @Test
    void contentOnceWantedKeepsTheFillThatEveryoneLeft() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, CONTENT.length));
        final var upstream = new FedUpstream(OptionalLong.empty(), Contents.sha256(CONTENT));
        final var describer = request(cache, upstream);
        final var description = describing(describer);
        cache.awaitParked(1);
        final var joining = request(cache, UNUSED);
        final var reading = new Request(joining::open);
        cache.awaitParked(2);
        joining.close();
        reading.failure(AsynchronousCloseException.class);
        describer.close();
        assertThrows(ExecutionException.class, description::get);
        upstream.send(CONTENT);
        upstream.end();
        cache.assertNothingLeft();
        assertTrue(cache.index().find(TestCache.JAR.key()).isPresent());
        assertEquals(List.of(), cache.failures());
    }

    /** The request for the content joins before the upstream answers, and stays or leaves again. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void requestForContentKeepsTheFillThatDescriptionStarted(final boolean leaves) throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var answering = new Checkpoint();
        final var description = describing(request(cache, held(upstream, answering)));
        cache.awaitParked(1);
        final var joining = request(cache, UNUSED);
        final var reading = new Request(joining::open);
        cache.awaitParked(2);
        if (leaves) {
            joining.close();
            reading.failure(AsynchronousCloseException.class);
        }
        answering.open();
        assertEquals(unverified(CONTENT, Optional.empty()), description.get());
        upstream.send(CONTENT);
        upstream.end();
        if (!leaves) {
            assertArrayEquals(CONTENT, reading.body());
        }
        cache.assertNothingLeft();
        assertTrue(cache.index().find(TestCache.JAR.key()).isPresent());
        assertEquals(1, upstream.fetches());
    }

    /** The fill that ends at its head is still closing its response when the request for the content comes. */
    @Test
    void fillEndedAtItsHeadCannotBeJoined() throws Exception {
        final var cache = new TestCache(this.root);
        final var head = new FedUpstream(CONTENT);
        final var closing = new Checkpoint();
        head.onClose(closing);
        final var description = describing(request(cache, head));
        closing.awaitArrival();
        assertEquals(0, cache.fills().joinableFills());
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        closing.open();
        assertEquals(unverified(CONTENT, Optional.empty()), description.get());
        cache.assertNothingLeft();
    }

    /** Between being given up and ending, which no test can hold for a request, checked on the fill itself. */
    @Test
    void onlyFillThatNobodyWantedContentOfIsGivenUpAtItsHead() throws FillException {
        final var joinable = new HashMap<Resource, Fill>();
        final var fill = new Fill(TestCache.JAR, new ReentrantLock(), joinable, () -> {
        }, () -> 0);
        joinable.put(TestCache.JAR, fill);
        final var pending = new Quota("pending", 2);
        pending.take();
        pending.take();
        fill.watch(pending, false, Optional.empty());
        assertTrue(fill.giveUpIfUnwanted());
        assertEquals(Map.of(), joinable);
        joinable.put(TestCache.JAR, fill);
        fill.watch(pending, true, Optional.empty()).close();
        assertFalse(fill.giveUpIfUnwanted());
        assertEquals(Map.of(TestCache.JAR, fill), joinable);
    }

    @ParameterizedTest
    @EnumSource(Reason.class)
    void failureReachesTheDescription(final Reason reason) throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
        final var small = new byte[1];
        final var holder = new FedUpstream(CONTENT);
        final Optional<Request> running = reason == Reason.BUSY ? Optional.of(cache.request(holder)) : Optional.empty();
        running.ifPresent(_ -> holder.send(CONTENT));
        final ContentSource source = switch (reason) {
            case BUSY -> UNUSED;
            case NOT_FOUND -> () -> {
                throw FillException.notFound("404");
            };
            case FAILED -> Contents.sending(Contents.corrupted(small), small);
        };
        final var request = cache.fills().request(TestCache.resource("other"), "client", source);
        assertEquals(reason, assertThrows(FillException.class, request::describe).reason());
        if (running.isPresent()) {
            holder.end();
            assertArrayEquals(CONTENT, running.get().body());
        }
        cache.assertNothingLeft();
        assertEquals(reason == Reason.NOT_FOUND ? 0 : 1, cache.failures().size());
    }

    @Test
    void closingEndsTheWaitForTheDescription() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var answering = new Checkpoint();
        final var request = request(cache, held(upstream, answering));
        final var description = describing(request);
        cache.awaitParked(1);
        request.close();
        final var failure = assertThrows(ExecutionException.class, description::get);
        assertInstanceOf(AsynchronousCloseException.class, failure.getCause());
        assertEquals(0, cache.fills().pendingRequests());
        answering.open();
        assertNothingStored(cache);
        final var closed = request(cache, UNUSED);
        closed.close();
        assertThrows(AsynchronousCloseException.class, closed::describe);
    }
}
