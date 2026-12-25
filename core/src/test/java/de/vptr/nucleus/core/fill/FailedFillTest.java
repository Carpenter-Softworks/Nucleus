package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.Resource;

/**
 * What requests get when a fill fails. There is one place for fills and no wait for it, so a fill that keeps its place
 * makes the next one fail.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FailedFillTest {

    private static final byte[] CONTENT = Contents.ofLength(2 * HOLD_BACK + 1000);
    private static final int RELEASED = CONTENT.length - HOLD_BACK;
    private static final OptionalLong LENGTH = OptionalLong.of(CONTENT.length);
    private static final FedUpstream.Step END = (buffer, offset) -> -1;

    @TempDir
    private Path root;
    private TestCache cache;

    /** Only the corrupt body has a digest to fail: the others must be refused without one. */
    private static Stream<Arguments> bodies() {
        return Stream.of(
                body("corrupt", new FedUpstream(CONTENT), Contents.corrupted(CONTENT), END, "but expected one of"),
                body("short", new FedUpstream(LENGTH), Arrays.copyOf(CONTENT, CONTENT.length - 1), END,
                        "sent 132071 of the 132072 bytes it declared"),
                body("overlong", new FedUpstream(LENGTH), CONTENT, (buffer, offset) -> 1,
                        "sent more than the 132072 bytes it declared"),
                body("throwing", new FedUpstream(LENGTH), CONTENT, (buffer, offset) -> {
                    throw new IOException("reset");
                }, "reset"), body("broken", new FedUpstream(LENGTH), CONTENT, (buffer, offset) -> {
                    throw new IllegalStateException("bug");
                }, "died of a defect"), body("dying", new FedUpstream(LENGTH), CONTENT, (buffer, offset) -> {
                    throw new AssertionError("stack overflow");
                }, "died of an error"));
    }

    private static Arguments body(final String name, final FedUpstream upstream, final byte[] sent,
            final FedUpstream.Step last, final String expected) {
        return argumentSet(name, upstream, sent, last, expected);
    }

    @BeforeEach
    void openCache() throws IOException {
        this.cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
    }

    /** Nothing refused is kept, and the failure does not stand in the way of the next request. */
    private void assertNextRequestSucceeds() throws Exception {
        this.cache.assertNothingLeft();
        assertEquals(List.of(), this.cache.filesIn(""));
        assertEquals(Optional.empty(), this.cache.index().find(TestCache.JAR.key()));
        assertArrayEquals(CONTENT, this.cache.request(Contents.sending(CONTENT, CONTENT)).body());
        this.cache.assertNothingLeft();
    }

    /** Every reader has all it may have, and waits for the rest, when the body turns out to be bad. */
    @ParameterizedTest
    @MethodSource("bodies")
    void badBodyFailsEveryReaderShortOfTheEnd(final FedUpstream upstream, final byte[] sent,
            final FedUpstream.Step last, final String expected) throws Exception {
        final var requests = Stream.generate(() -> this.cache.request(upstream)).limit(3).toList();
        TestCache.await(() -> this.cache.fills().pendingRequests() == 3);
        upstream.send(sent);
        this.cache.awaitParked(3);
        upstream.feed(last);
        final var failures = new HashSet<FillException>();
        for (final var request : requests) {
            final var failure = request.failure(FillException.class);
            assertEquals(Reason.FAILED, failure.reason());
            assertArrayEquals(Arrays.copyOf(CONTENT, RELEASED), request.received());
            failures.add(failure);
        }
        assertEquals(3, failures.size(), "each request gets an exception of its own");
        assertEquals(List.of(), this.cache.filesIn("staging"), "the file goes before the failure shows");
        this.cache.awaitFillsOver();
        assertEquals(1, this.cache.failures().size());
        final var cause = this.cache.failures().getFirst();
        assertTrue(cause.toString().contains(expected), cause::toString);
        failures.forEach(failure -> assertSame(cause, failure.getCause()));
        assertEquals(1, upstream.fetches());
        this.assertNextRequestSucceeds();
    }

    @Test
    void errorEndsTheFillAndItsThread() throws Exception {
        final var error = new AssertionError("bug");
        this.cache.request(() -> {
            throw error;
        }).failure(FillException.class);
        this.cache.awaitFillsOver();
        assertEquals(List.of(error), this.cache.errors());
        assertEquals(1, this.cache.failures().size());
        this.assertNextRequestSucceeds();
    }

    /** The requests wait for one fill when the upstream answers. */
    @Test
    void missingContentIsAnAnswerToEveryRequestAndNoFailure() throws Exception {
        final var answering = new Checkpoint();
        final ContentSource missing = () -> {
            answering.run();
            throw FillException.notFound("404");
        };
        final var requests = Stream.generate(() -> this.cache.request(missing)).limit(3).toList();
        this.cache.awaitParked(3);
        answering.open();
        for (final var request : requests) {
            assertEquals(Reason.NOT_FOUND, request.failure(FillException.class).reason());
        }
        this.cache.awaitFillsOver();
        assertEquals(List.of(), this.cache.failures());
        // Nobody asks the upstream again before that.
        this.cache.passTime(Duration.ofMinutes(1));
        this.assertNextRequestSucceeds();
    }

    @ParameterizedTest
    @ValueSource(longs = { -1, Long.MIN_VALUE })
    void negativeLengthIsRefusedBeforeAnythingIsRead(final long length) throws Exception {
        final var upstream = new FedUpstream(OptionalLong.of(length));
        upstream.feedAhead((buffer, offset) -> {
            throw new IOException("the body was read");
        });
        final var closed = new Checkpoint();
        closed.open();
        upstream.onClose(closed);
        final var failure = this.cache.request(upstream).fillFailure(IOException.class);
        assertEquals("The upstream declared a length of " + length + " bytes, which is below zero",
                failure.getMessage());
        closed.awaitArrival();
        this.assertNextRequestSucceeds();
    }

    @Test
    void defectReachesRequestsAndListenerWithoutItsText() throws Exception {
        final var defect = new IllegalStateException("password=hunter2");
        final var failure = this.cache.request(() -> {
            throw defect;
        }).failure(FillException.class);
        final var cause = Objects.requireNonNull(failure.getCause());
        assertSame(defect, cause.getCause());
        final var texts = failure.getMessage() + " " + cause.getMessage();
        assertFalse(texts.contains("hunter2"), texts);
        this.assertNextRequestSucceeds();
        assertEquals(List.of(cause), this.cache.failures());
    }

    @Test
    void contentWithoutLengthFailsBeforeOpenReturns() throws Exception {
        final var upstream = new FedUpstream(OptionalLong.empty(), Contents.sha256(CONTENT));
        final var request = this.cache.request(upstream);
        upstream.send(Contents.corrupted(CONTENT));
        assertEquals(1, this.cache.fills().pendingRequests());
        upstream.end();
        request.fillFailure(UntrustedContentException.class);
        assertEquals(0, request.received().length);
        this.assertNextRequestSucceeds();
    }

    @Test
    void bodyThatFailsToCloseIsRefused() throws Exception {
        final var upstream = new FedUpstream(CONTENT);
        upstream.onClose(() -> {
            throw new IOException("checksum");
        });
        final var request = this.cache.request(upstream);
        upstream.send(CONTENT);
        upstream.end();
        assertEquals("checksum", request.fillFailure(IOException.class).getMessage());
        this.assertNextRequestSucceeds();
    }

    @Test
    void refusedLevelClosesTheResponse() throws Exception {
        final var upstream = new FedUpstream(OptionalLong.of(1));
        final var closed = new Checkpoint();
        closed.open();
        upstream.onClose(closed);
        final var strict = new Resource(TestCache.JAR.key(), Optional.empty(), Verification.VERIFIED);
        final var failure =
                assertThrows(FillException.class, () -> this.cache.fills().request(strict, "client", upstream).open());
        assertInstanceOf(UntrustedContentException.class, failure.getCause());
        closed.awaitArrival();
        this.assertNextRequestSucceeds();
    }

    @Test
    void failedPublicationFailsTheReaders() throws Exception {
        final var cause = new IOException("connection reset");
        this.cache.index().beforePublish(() -> {
            throw cause;
        });
        assertSame(cause, this.cache.request(Contents.sending(CONTENT, CONTENT)).fillFailure(IOException.class));
        this.cache.index().beforePublish(() -> {
        });
        assertArrayEquals(CONTENT, this.cache.request(Contents.sending(CONTENT, CONTENT)).body());
        this.cache.assertNothingLeft();
    }

    /** The second request joins before the executor refuses. */
    @Test
    void refusedThreadFailsEveryRequest() throws Exception {
        final var refusal = new RejectedExecutionException("shut down");
        this.cache.beforeExecute(() -> {
            TestCache.await(() -> this.cache.fills().pendingRequests() == 2);
            throw refusal;
        });
        final var upstream = new FedUpstream(CONTENT);
        final var requests = List.of(this.cache.request(upstream), this.cache.request(upstream));
        for (final var request : requests) {
            assertSame(refusal, request.fillFailure(IOException.class).getCause());
        }
        assertEquals(1, this.cache.failures().size());
        assertEquals(0, upstream.fetches());
        this.cache.beforeExecute(() -> {
        });
        this.assertNextRequestSucceeds();
    }

    @Test
    void throwingListenerStrandsNobody() throws Exception {
        final var bug = new IllegalStateException("log");
        this.cache.afterFailure(() -> {
            throw bug;
        });
        this.cache.request(() -> {
            throw new IOException("not found");
        }).failure(FillException.class);
        this.cache.assertNothingLeft();
        assertEquals(List.of(bug), this.cache.errors());
        this.cache.beforeExecute(() -> {
            throw new RejectedExecutionException();
        });
        assertSame(bug, this.cache.request(new FedUpstream(CONTENT)).failure(IllegalStateException.class));
        this.cache.beforeExecute(() -> {
        });
        this.assertNextRequestSucceeds();
    }

    /** The failing fill has already deleted its file, but its requests do not know of the failure yet. */
    @Test
    void requestJoiningFailingFillSharesItsFailure() throws Exception {
        final var upstream = new FedUpstream(CONTENT);
        final var closing = new Checkpoint();
        upstream.onClose(closing);
        final var early = this.cache.request(upstream);
        upstream.send(CONTENT);
        upstream.feed((buffer, offset) -> {
            throw new IOException("reset");
        });
        closing.awaitArrival();
        assertEquals(List.of(), this.cache.filesIn("staging"));
        final var late = this.cache.request(new FedUpstream(CONTENT));
        this.cache.awaitParked(2);
        assertEquals(List.of(), this.cache.failures());
        closing.open();
        final var cause = early.fillFailure(IOException.class);
        assertSame(cause, late.fillFailure(IOException.class));
        assertEquals("reset", cause.getMessage());
        this.assertNextRequestSucceeds();
        assertEquals(List.of(cause), this.cache.failures());
    }
}
