package de.vptr.nucleus.core.upstream;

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SharedFetchTest {

    private final AtomicInteger runs = new AtomicInteger();
    private final CompletableFuture<Void> release = new CompletableFuture<>();
    private final List<SharedFetch<Object>> failed = new CopyOnWriteArrayList<>();

    /** A call of {@link SharedFetch#get} on a thread of its own. */
    private record Call(Thread thread, FutureTask<Object> result) {
    }

    private static Call call(final SharedFetch<Object> fetch) {
        final var result = new FutureTask<>(() -> fetch.get("Interrupted while testing"));
        return new Call(Thread.ofVirtual().start(result), result);
    }

    private static void await(final BooleanSupplier state) {
        while (!state.getAsBoolean()) {
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(1));
        }
    }

    /** Waits until the call waits for the fetch of another. */
    private static void awaitJoined(final Thread thread) {
        await(() -> thread.getState() == Thread.State.WAITING
                && Stream.of(thread.getStackTrace()).anyMatch(TokenCacheTest::waitsForFetch));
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
        }, this.failed::add);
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
        assertTrue(this.failed.isEmpty());
    }

    @ParameterizedTest
    @MethodSource("failures")
    void givesAllTheVeryFailure(final Throwable failure) throws Exception {
        final var fetch = new SharedFetch<Object>(() -> {
            this.hold();
            return fail(failure);
        }, this.failed::add);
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
        assertEquals(List.of(fetch), this.failed);
    }

    @Test
    void reportsFailureBeforeAnyoneIsTold() throws Exception {
        final var reported = new CompletableFuture<Void>();
        final var fetch = new SharedFetch<Object>(() -> {
            this.hold();
            throw new IOException("refused");
        }, failure -> {
            this.failed.add(failure);
            reported.join();
        });
        final var first = this.running(fetch);
        final var second = call(fetch);
        awaitJoined(second.thread());

        this.release.complete(null);
        await(() -> !this.failed.isEmpty() && first.thread().getState() == Thread.State.WAITING);

        assertEquals(Thread.State.WAITING, second.thread().getState());
        assertEquals(Optional.empty(), fetch.result());
        reported.complete(null);
        assertThrows(ExecutionException.class, second.result()::get);
        assertSame(fetch, this.failed.getFirst());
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
        assertTrue(this.failed.isEmpty());
    }
}
