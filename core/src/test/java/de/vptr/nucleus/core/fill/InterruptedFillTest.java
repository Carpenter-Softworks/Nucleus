package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static de.vptr.nucleus.core.fill.Stored.INDEX;
import static de.vptr.nucleus.core.fill.Stored.NEW;
import static de.vptr.nucleus.core.fill.Stored.STALE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** What an interrupt of the fills, as at a stop, leaves of them. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class InterruptedFillTest {

    private static final byte[] CONTENT = Contents.ofLength(2 * HOLD_BACK + 1000);
    /** Enough for readers to have some of the content. */
    private static final int SENT = HOLD_BACK + 1000;

    @TempDir
    private Path root;

    /** Where a fill that has a part of its content meets the interrupt. */
    enum Meets {
        READ(InterruptedIOException.class), WRITE(ClosedByInterruptException.class);

        private final Class<? extends IOException> failure;

        Meets(final Class<? extends IOException> failure) {
            this.failure = failure;
        }

        /** Interrupts the fill, which waits for more of its content. */
        void interrupt(final TestCache cache, final FedUpstream upstream, final byte[] content) {
            if (this == READ) {
                cache.interruptFills();
            } else {
                // On the fill's thread, so that the interrupt is there before what was read is written.
                upstream.feed((buffer, offset) -> {
                    cache.interruptFills();
                    return FedUpstream.part(content, SENT, SENT + 1000).read(buffer, offset);
                });
            }
        }
    }

    private void assertNothingStored(final TestCache cache) throws IOException {
        cache.assertNothingLeft();
        assertEquals(Optional.empty(), cache.index().find(TestCache.JAR.key()));
        assertEquals(List.of(), cache.filesIn("blobs"));
    }

    @Test
    void interruptEndsTheWaitForPlace() throws Exception {
        final var cache = new TestCache(this.root, TestCache.queueing(1, 9, 9));
        final var running = new FedUpstream(CONTENT);
        final var first = cache.request(running);
        running.send(CONTENT, 0, SENT);
        final var queued = new FedUpstream(CONTENT);
        final var second = cache.request(TestCache.resource("other"), queued);
        cache.awaitParked(2);
        cache.awaitQueued();
        // The waiting one first and alone: the end of the other frees its place, which the waiting one can take before
        // its own interrupt comes.
        cache.interruptLastFill();
        second.fillFailure(InterruptedIOException.class);
        cache.interruptFills();
        first.fillFailure(InterruptedIOException.class);
        this.assertNothingStored(cache);
        assertEquals(0, queued.fetches());
    }

    @ParameterizedTest
    @EnumSource(Meets.class)
    void interruptBetweenChunksEndsTheFill(final Meets meets) throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var request = cache.request(upstream);
        upstream.send(CONTENT, 0, SENT);
        meets.interrupt(cache, upstream, CONTENT);
        request.fillFailure(meets.failure);
        this.assertNothingStored(cache);
    }

    /**
     * The publication meets the interrupt when it makes the file durable, after it recorded the first use: the index of
     * this test ignores an interrupt, while a statement in PostgreSQL can meet it before.
     */
    @Test
    void interruptAtTheEndOfTheBodyStoresNothing() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var request = cache.request(upstream);
        upstream.send(CONTENT);
        upstream.feed((buffer, offset) -> {
            cache.interruptFills();
            return -1;
        });
        request.fillFailure(ClosedByInterruptException.class);
        assertArrayEquals(Arrays.copyOf(CONTENT, CONTENT.length - HOLD_BACK), request.received());
        this.assertNothingStored(cache);
        assertEquals(Contents.sha256(CONTENT), cache.index().claimFirstUse(TestCache.JAR.key(), Contents.sha256(NEW)));
    }

    @ParameterizedTest
    @EnumSource(Meets.class)
    void interruptedRefreshGivesNoStaleCopy(final Meets meets) throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, INDEX, STALE);
        final var entry = cache.index().find(INDEX.key());
        final var upstream = new FedUpstream(CONTENT);
        final var request = cache.request(INDEX, upstream);
        upstream.send(CONTENT, 0, SENT);
        meets.interrupt(cache, upstream, CONTENT);
        request.fillFailure(meets.failure);
        cache.assertNothingLeft();
        assertEquals(0, request.received().length);
        assertEquals(List.of(), cache.stale());
        assertEquals(entry, cache.index().find(INDEX.key()));
    }
}
