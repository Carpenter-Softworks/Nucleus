package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** What becomes of a fill that waits for its place. In each test one fill holds the only place there is. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class QueuedFillTest {

    private static final byte[] CONTENT = Contents.ofLength(2 * HOLD_BACK + 1000);

    @TempDir
    private Path root;
    private TestCache cache;
    /** The upstream of the fill that has the place, which has sent all its content and waits for the end. */
    private FedUpstream running;
    private Request first;

    @BeforeEach
    void takeThePlace() throws IOException {
        this.cache = new TestCache(this.root, TestCache.queueing(1, 9, 9));
        this.running = new FedUpstream(CONTENT);
        this.first = this.cache.request(this.running);
        this.running.send(CONTENT);
        this.cache.awaitParked(1);
    }

    private BlobRequest request(final ContentSource source) {
        return this.cache.fills().request(TestCache.resource("other"), "client", source);
    }

    @Test
    void countsOnlyFillsWithPlaces() throws Exception {
        final var queued = new Request(request(Contents.sending(CONTENT, CONTENT))::open);
        this.cache.awaitParked(2);
        this.cache.awaitQueued();
        assertEquals(1, this.cache.fills().runningFills());
        this.running.end();
        assertArrayEquals(CONTENT, this.first.body());
        assertArrayEquals(CONTENT, queued.body());
        TestCache.await(() -> this.cache.fills().runningFills() == 0);
    }

    @Test
    void queuedFillNobodyWaitsForEndsWithNoFetch() throws Exception {
        final var queued = new FedUpstream(CONTENT);
        final var request = request(queued);
        final var opening = new Request(request::open);
        this.cache.awaitParked(2);
        this.cache.awaitQueued();
        request.close();
        opening.failure(AsynchronousCloseException.class);
        TestCache.await(() -> this.cache.fills().joinableFills() == 1);
        final var later = new Request(request(Contents.sending(CONTENT, CONTENT))::open);
        this.cache.awaitParked(2);
        this.running.end();
        assertArrayEquals(CONTENT, this.first.body());
        assertArrayEquals(CONTENT, later.body());
        this.cache.assertNothingLeft();
        assertEquals(0, queued.fetches());
        // Or a client could fill the log by coming and going.
        assertEquals(List.of(), this.cache.failures());
    }

    @Test
    void queuedFillWithRequestLeftGoesOn() throws Exception {
        final ContentSource sending = Contents.sending(CONTENT, CONTENT);
        final var leaving = request(sending);
        final var left = new Request(leaving::open);
        this.cache.awaitParked(2);
        final var staying = new Request(request(sending)::open);
        this.cache.awaitParked(3);
        leaving.close();
        left.failure(AsynchronousCloseException.class);
        this.running.end();
        assertArrayEquals(CONTENT, this.first.body());
        assertArrayEquals(CONTENT, staying.body());
        this.cache.assertNothingLeft();
        assertEquals(List.of(), this.cache.failures());
    }

    /** The clock of a fill starts when it has its place, however long that took. */
    @Test
    void waitForPlaceIsNoFillTime() throws Exception {
        final var queued = new Request(request(Contents.sending(CONTENT, CONTENT))::open);
        this.cache.awaitParked(2);
        this.cache.awaitQueued();
        this.cache.passTime(Duration.ofHours(2));
        this.running.end();
        assertArrayEquals(CONTENT, this.first.body());
        assertArrayEquals(CONTENT, queued.body());
        this.cache.assertNothingLeft();
    }
}
