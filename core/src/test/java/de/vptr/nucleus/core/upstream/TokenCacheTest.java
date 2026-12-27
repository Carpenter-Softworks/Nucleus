package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import de.vptr.nucleus.core.config.Secret;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TokenCacheTest {

    private static final Duration LIFETIME = Duration.ofSeconds(90);
    private static final Challenge CHALLENGE = new Challenge("https://auth.test/token", Optional.of("registry"));

    /** About to overflow, as a clock that is compared by its difference may. */
    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 1);
    private final AtomicInteger fetches = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile TokenCache.Source source = (_, _) -> this.token("token-" + this.fetches.get());
    private final TokenCache cache = new TokenCache((challenge, scope) -> {
        this.fetches.incrementAndGet();
        return this.source.fetch(challenge, scope);
    }, this.nanos::get);

    /** A request for a token on a thread of its own. */
    private record Call(Thread thread, FutureTask<Secret> result) {

        String get() throws InterruptedException, ExecutionException {
            return this.result.get().reveal();
        }
    }

    private TokenService.Token token(final String text) {
        return new TokenService.Token(new Secret(text), LIFETIME);
    }

    private Secret get(final String scope) throws IOException {
        return this.cache.get(scope, CHALLENGE, Optional.empty());
    }

    private String cached(final String scope) {
        return this.cache.cached(scope).map(Secret::reveal).orElse("");
    }

    private Call call(final Challenge challenge, final Optional<Secret> refused) {
        final var result = new FutureTask<>(() -> this.cache.get("a", challenge, refused));
        return new Call(Thread.ofVirtual().start(result), result);
    }

    private Call call() {
        return this.call(CHALLENGE, Optional.empty());
    }

    private static void await(final BooleanSupplier state) {
        while (!state.getAsBoolean()) {
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(1));
        }
    }

    static boolean waitsForFetch(final StackTraceElement frame) {
        return FutureTask.class.getName().equals(frame.getClassName()) && "awaitDone".equals(frame.getMethodName());
    }

    /** Waits until the call waits for the fetch of another. */
    private static void awaitJoined(final Call call) {
        await(() -> call.thread().getState() == Thread.State.WAITING
                && Stream.of(call.thread().getStackTrace()).anyMatch(TokenCacheTest::waitsForFetch));
    }

    /** A call whose fetch is held until {@link #release}. */
    private Call fetching() {
        final var call = this.call();
        // Being counted is not enough: the held source may read the counter again after that.
        await(() -> Stream.of(call.thread().getStackTrace()).anyMatch(frame -> "hold".equals(frame.getMethodName())));
        return call;
    }

    private void hold() throws InterruptedIOException {
        try {
            this.release.await();
        } catch (final InterruptedException e) {
            final var interruption = new InterruptedIOException("Interrupted while held");
            interruption.initCause(e);
            throw interruption;
        }
    }

    /** Holds the first fetch; later ones answer at once. */
    private void holdFirst() {
        this.source = (_, _) -> {
            final var number = this.fetches.get();
            if (number == 1) {
                this.hold();
            }
            return this.token("token-" + number);
        };
    }

    @Test
    void keepsTokenForItsLifetime() throws IOException {
        assertEquals("", this.cached("a"));
        final var first = this.get("a");

        this.nanos.addAndGet(LIFETIME.toNanos() - 1);
        assertEquals("token-1", this.cached("a"));
        assertSame(first, this.get("a"));
        this.nanos.incrementAndGet();
        assertEquals("", this.cached("a"));
        assertEquals("token-2", this.get("a").reveal());
    }

    @Test
    void countsTheTimeFromBeforeTheRequest() throws IOException {
        this.source = (_, _) -> {
            this.nanos.addAndGet(LIFETIME.toNanos() - 1);
            return this.token("slow");
        };
        this.get("a");

        assertEquals("slow", this.cached("a"));
        this.nanos.incrementAndGet();
        assertEquals("", this.cached("a"));
    }

    @Test
    void keepsOneTokenForEachScope() throws IOException {
        this.get("a");
        this.get("b");

        assertEquals("token-1", this.cached("a"));
        assertEquals("token-2", this.cached("b"));
    }

    /** Also if the token service gives the same text again. */
    @ParameterizedTest
    @CsvSource({ "true", "false" })
    void fetchesOnceForAllWhoseTokenWasRefused(final boolean sameText) throws IOException {
        this.source = (_, _) -> this.token(sameText ? "same" : "token-" + this.fetches.get());
        final var refused = Optional.of(this.get("a"));

        final var renewed = this.cache.get("a", CHALLENGE, refused);

        assertSame(renewed, this.cache.get("a", CHALLENGE, refused));
        assertEquals(2, this.fetches.get());
    }

    @ParameterizedTest
    @CsvSource({ "https://auth.test/token, another", "https://auth.test/other, registry" })
    void fetchesAnewForAnotherChallenge(final String realm, final String service) throws IOException {
        this.get("a");

        this.cache.get("a", new Challenge(realm, Optional.of(service)), Optional.empty());

        assertEquals(2, this.fetches.get());
        assertEquals("token-2", this.cached("a"));
    }

    @Test
    void sharesOneFetchThatNobodyWaitsForBeforeTheAnswer() throws Exception {
        this.holdFirst();
        final var first = this.fetching();
        // The first request of a fill does not wait, and another scope is not held up.
        assertEquals("", this.cached("a"));
        assertEquals("token-2", this.get("b").reveal());
        final var second = this.call();
        awaitJoined(second);

        this.release.countDown();

        assertEquals("token-1", first.get());
        assertEquals("token-1", second.get());
        assertEquals(2, this.fetches.get());
    }

    private static Stream<Throwable> failures() {
        return Stream.of(new UpstreamUnavailableException("down"), new BrokenBodyException("broke off"),
                new FetchDeniedException("denied"), new IOException("refused"), new IllegalStateException("a bug"),
                new LinkageError("broken"));
    }

    private static TokenService.Token fail(final Throwable failure) throws IOException {
        if (failure instanceof final IOException io) {
            throw io;
        }
        if (failure instanceof final Error error) {
            throw error;
        }
        throw (RuntimeException) failure;
    }

    @ParameterizedTest
    @MethodSource("failures")
    void sharesTheFailureAndTriesAnew(final Throwable failure) throws Exception {
        this.source = (_, _) -> {
            this.hold();
            return fail(failure);
        };
        final var first = this.fetching();
        final var second = this.call();
        awaitJoined(second);

        this.release.countDown();

        for (final var call : new Call[] { first, second }) {
            assertSame(failure, assertThrows(ExecutionException.class, call::get).getCause());
        }
        assertEquals("", this.cached("a"));
        assertSame(failure, assertThrows(Throwable.class, () -> this.get("a")));
        assertEquals(2, this.fetches.get());
    }

    /** While the test holds the cache's lock, the fetch cannot take its entry out, so nobody may be told yet. */
    @Test
    void removesFailedFetchBeforeAnyoneIsTold() throws Exception {
        this.source = (_, _) -> {
            this.hold();
            throw new IOException("refused");
        };
        final var first = this.fetching();
        final var second = this.call();
        awaitJoined(second);

        synchronized (this.cache) {
            this.release.countDown();
            await(() -> first.thread().getState() == Thread.State.BLOCKED);

            assertEquals(Thread.State.WAITING, second.thread().getState());
        }
        assertThrows(ExecutionException.class, second::get);
    }

    @Test
    void keepsTheEntryThatTookThePlaceOfOneThatFails() throws Exception {
        this.source = (challenge, _) -> {
            if (CHALLENGE.equals(challenge)) {
                this.hold();
                throw new IOException("refused");
            }
            return this.token("other");
        };
        final var first = this.fetching();
        this.cache.get("a", new Challenge("https://auth.test/other", Optional.empty()), Optional.empty());

        this.release.countDown();

        assertThrows(ExecutionException.class, first::get);
        assertEquals("other", this.cached("a"));
    }

    @Test
    void endsTheWaitOfInterruptedThreadOnly() throws Exception {
        this.holdFirst();
        final var first = this.fetching();
        final var other = this.call();
        awaitJoined(other);
        final var interrupted = new InterruptedRead(() -> this.get("a"));
        interrupted.awaitFrame(TokenCacheTest::waitsForFetch);

        interrupted.interrupt();
        this.release.countDown();

        assertEquals("token-1", first.get());
        assertEquals("token-1", other.get());
        assertEquals(1, this.fetches.get());
    }

    @Test
    void dropsTheOldestBeyondItsBound() throws IOException {
        for (var number = 0; number < 256; number++) {
            this.get("scope-" + number);
        }
        assertEquals("token-1", this.cached("scope-0"));
        // Replaced, the first is the newest, and the second the oldest.
        this.cache.get("scope-0", CHALLENGE, this.cache.cached("scope-0"));
        this.get("scope-256");

        assertEquals("token-257", this.cached("scope-0"));
        assertEquals("", this.cached("scope-1"));
        assertEquals("token-3", this.cached("scope-2"));
        assertEquals("token-258", this.cached("scope-256"));
    }

    @Test
    void answersWhoWaitsForAnEntryThatWasPutOut() throws Exception {
        this.holdFirst();
        final var first = this.fetching();
        final var second = this.call();
        awaitJoined(second);
        for (var number = 0; number < 256; number++) {
            this.get("scope-" + number);
        }

        this.release.countDown();

        assertEquals("token-1", first.get());
        assertEquals("token-1", second.get());
        assertEquals("", this.cached("a"));
    }
}
