package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.UpstreamChecks.await;
import static de.vptr.nucleus.core.upstream.UpstreamChecks.awaitJoined;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SharedFetchTest {

    private final AtomicInteger runs = new AtomicInteger();
    private final CompletableFuture<Void> release = new CompletableFuture<>();
    private final AtomicInteger failed = new AtomicInteger();

    /** A call of {@link SharedFetch#get} on a thread of its own. */
    private record Call(Thread thread, FutureTask<Object> result) {
    }

    private static Call call(final SharedFetch<Object> fetch) {
        final var result = new FutureTask<>(() -> fetch.get("Interrupted while testing"));
        return new Call(Thread.ofVirtual().start(result), result);
    }

    /** A call whose source runs and is held until {@link #release}. */
    private Call running(final SharedFetch<Object> fetch) {
        final var call = call(fetch);
        await(() -> this.runs.get() == 1);
        return call;
    }

    /** Counts a run of the source and holds it. */
    private void hold() {
        this.runs.incrementAndGet();
        this.release.join();
    }

    /** A fetch whose source is held and then returns a new object. */
    private SharedFetch<Object> held() {
        return new SharedFetch<>(() -> {
            this.hold();
            return new Object();
        }, this.failed::incrementAndGet);
    }

    private static Stream<Throwable> failures() {
        return Stream.of(new UpstreamUnavailableException("down"), new IOException("refused"),
                new IllegalStateException("a bug"), new LinkageError("broken"));
    }

    private static Object fail(final Throwable failure) throws IOException {
        if (failure instanceof final IOException io) {
            throw io;
        }
        if (failure instanceof final Error error) {
            throw error;
        }
        throw (RuntimeException) failure;
    }

    @Test
    void runsOnceForAll() throws Exception {
        final var fetch = this.held();
        assertEquals(Optional.empty(), fetch.result());
        final var calls = new ArrayList<Call>();
        calls.add(this.running(fetch));
        assertEquals(Optional.empty(), fetch.result());
        for (var number = 0; number < 3; number++) {
            final var call = call(fetch);
            awaitJoined(call.thread());
            calls.add(call);
        }

        this.release.complete(null);

        final var value = calls.getFirst().result().get();
        for (final var call : calls) {
            assertSame(value, call.result().get());
        }
        assertSame(value, fetch.result().orElseThrow());
        assertSame(value, fetch.get("unused"));
        assertEquals(1, this.runs.get());
        assertEquals(0, this.failed.get());
    }

    @ParameterizedTest
    @MethodSource("failures")
    void givesAllTheVeryFailure(final Throwable failure) throws Exception {
        final var fetch = new SharedFetch<Object>(() -> {
            this.hold();
            return fail(failure);
        }, this.failed::incrementAndGet);
        final var first = this.running(fetch);
        final var second = call(fetch);
        awaitJoined(second.thread());

        this.release.complete(null);

        for (final var call : List.of(first, second)) {
            assertSame(failure, assertThrows(ExecutionException.class, call.result()::get).getCause());
        }
        assertSame(failure, assertThrows(Throwable.class, () -> fetch.get("unused")));
        assertEquals(Optional.empty(), fetch.result());
        assertEquals(1, this.runs.get());
        assertEquals(1, this.failed.get());
    }

    @Test
    void reportsFailureBeforeAnyoneIsTold() throws Exception {
        final var reported = new CompletableFuture<Void>();
        final var fetch = new SharedFetch<Object>(() -> {
            this.hold();
            throw new IOException("refused");
        }, () -> {
            this.failed.incrementAndGet();
            reported.join();
        });
        final var first = this.running(fetch);
        final var second = call(fetch);
        awaitJoined(second.thread());

        this.release.complete(null);
        await(() -> this.failed.get() > 0 && first.thread().getState() == Thread.State.WAITING);

        assertEquals(Thread.State.WAITING, second.thread().getState());
        assertEquals(Optional.empty(), fetch.result());
        reported.complete(null);
        assertThrows(ExecutionException.class, second.result()::get);
        assertEquals(1, this.failed.get());
    }

    @Test
    void endsTheWaitOfInterruptedThreadOnly() throws Exception {
        final var fetch = this.held();
        final var first = this.running(fetch);
        final var other = call(fetch);
        awaitJoined(other.thread());
        final var interrupted = new FutureTask<>(() -> {
            final var thrown = assertThrows(InterruptedIOException.class, () -> fetch.get("Interrupted while testing"));
            assertTrue(Thread.currentThread().isInterrupted());
            return thrown;
        });
        final var waiter = Thread.ofVirtual().start(interrupted);
        awaitJoined(waiter);

        waiter.interrupt();

        final var thrown = interrupted.get();
        assertEquals("Interrupted while testing", thrown.getMessage());
        assertInstanceOf(InterruptedException.class, thrown.getCause());
        this.release.complete(null);
        assertSame(first.result().get(), other.result().get());
        assertEquals(1, this.runs.get());
        assertEquals(0, this.failed.get());
    }
}
