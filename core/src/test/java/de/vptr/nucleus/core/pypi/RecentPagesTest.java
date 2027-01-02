package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.upstream.UpstreamChecks.await;
import static de.vptr.nucleus.core.upstream.UpstreamChecks.awaitJoined;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@SuppressWarnings("PMD.TooManyMethods") // one test for each rule of what is read and kept, and their helpers
class RecentPagesTest {

    private static final long TIME = Duration.ofMinutes(1).toNanos();
    private static final URI URL = URI.create("https://one.test/demo/?signed=1");
    /** The total of the pages that are kept, as by default. */
    private static final long KEPT = 64L << 20;
    /** A total below the largest page. */
    private static final int SMALL = 1 << 20;
    /** As many of the smallest entries as there is room for. */
    private static final int MOST = 1024;

    private static Mirrors one;
    private static Mirrors two;

    /** About to overflow, as a clock that is compared by its difference may. */
    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 1);
    private RecentPages pages = new RecentPages(KEPT, this.nanos::get);

    /** The body of an answer, which knows what was done with it. After its content it ends, or fails. */
    private static class Body extends FilterInputStream {

        private boolean failing;
        private boolean read;
        private boolean closed;

        private Body(final byte[] content) {
            super(new ByteArrayInputStream(content));
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            this.read = true;
            final var count = super.read(buffer, offset, length);
            if (count < 0 && this.failing) {
                throw new IOException("broke off");
            }
            return count;
        }

        @Override
        public void close() throws IOException {
            this.closed = true;
        }
    }

    @BeforeAll
    static void open() throws GeneralSecurityException, IOException {
        one = mirrors("https://one.test/");
        two = mirrors("https://two.test/");
    }

    @AfterAll
    static void close() throws IOException {
        one.close();
        two.close();
    }

    private static Mirrors mirrors(final String url) throws GeneralSecurityException, IOException {
        return new Mirrors(List.of(TestUpstream.loggingIn(url, "user", "password")), (host, cause) -> {
        }, Duration.ofMinutes(1));
    }

    private static Mirrors.Mirror mirror(final Mirrors mirrors) throws IOException {
        return mirrors.ask(found -> found);
    }

    private static UpstreamAnswer answer(final InputStream body, final OptionalLong length) {
        return new UpstreamAnswer(200, Map.of(), length, body, true, URL);
    }

    private static UpstreamAnswer answer(final String text) {
        return answer(new Body(text.getBytes(US_ASCII)), OptionalLong.empty());
    }

    private static OptionalLong length(final boolean declared, final int length) {
        return declared ? OptionalLong.of(length) : OptionalLong.empty();
    }

    private Optional<RecentPages.Page> get(final String project, final UpstreamAnswer answer) throws IOException {
        return this.pages.get(mirror(one), project, () -> answer);
    }

    /** {@link RecentPages#keeping} for a request that begins now. */
    private InputStream keeping(final String project, final UpstreamAnswer answer) throws IOException {
        return this.pages.keeping(mirror(one), project, this.pages.now(), answer);
    }

    private static String text(final Optional<RecentPages.Page> page) throws IOException {
        return new String(page.orElseThrow().open().readAllBytes(), US_ASCII);
    }

    /** Reads the page through {@link RecentPages#keeping} to its end. */
    private byte[] pass(final String project, final UpstreamAnswer answer) throws IOException {
        try (var body = this.keeping(project, answer)) {
            return body.readAllBytes();
        }
    }

    private void pass(final String project, final String text) throws IOException {
        this.pass(project, answer(text));
    }

    /** What is kept for the project: a page's text, or that it is too large; else nothing. It asks for nothing. */
    private String kept(final Mirrors mirrors, final String project) throws IOException {
        try {
            final var page = this.pages.get(mirror(mirrors), project, () -> {
                throw new UpstreamUnavailableException("not kept");
            });
            return page.isPresent() ? new String(page.get().open().readAllBytes(), US_ASCII) : "too large";
        } catch (final UpstreamUnavailableException e) {
            return "";
        }
    }

    private String kept(final String project) throws IOException {
        return this.kept(one, project);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void keepsPageAsItsAnswerWas(final boolean fromOrigin) throws IOException {
        final var body = new Body("page".getBytes(US_ASCII));
        final var answer = new UpstreamAnswer(200, Map.of(), OptionalLong.of(4), body, fromOrigin, URL);

        final var page = this.get("demo", answer).orElseThrow();

        assertTrue(body.closed);
        assertSame(URL, page.url());
        assertEquals(fromOrigin, page.fromOrigin());
        assertEquals("page", this.kept("demo"));
        assertEquals("page", this.kept("demo"));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void passesBodyOnAndKeepsItWithWhatItsAnswerSaid(final boolean fromOrigin) throws IOException {
        final var body = new Body("page".getBytes(US_ASCII));
        final var answer = new UpstreamAnswer(200, Map.of(), OptionalLong.of(4), body, fromOrigin, URL);

        try (var passed = this.keeping("demo", answer)) {
            assertEquals('p', passed.read());
            assertEquals("", this.kept("demo"));
            assertEquals("age", new String(passed.readAllBytes(), US_ASCII));
            // Asked again at its end, it stays as it is.
            assertEquals(-1, passed.read());
        }

        assertTrue(body.closed);
        final var page = this.pages.get(mirror(one), "demo", () -> answer("another")).orElseThrow();
        assertEquals("page", new String(page.open().readAllBytes(), US_ASCII));
        assertSame(URL, page.url());
        assertEquals(fromOrigin, page.fromOrigin());
    }

    @ParameterizedTest
    @CsvSource({ "true, page", "false, page", "true, too large", "false, too large" })
    void keepsForOneMinuteFromWhenItsRequestBegan(final boolean get, final String what) throws IOException {
        final var large = "too large".equals(what);
        final var body = new Body("page".getBytes(US_ASCII)) {
            private boolean slow;

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                if (!this.slow) {
                    this.slow = true;
                    RecentPagesTest.this.nanos.addAndGet(TIME / 4);
                }
                return super.read(buffer, offset, length);
            }
        };
        final var answer = answer(body, large ? OptionalLong.of(RecentPages.MAX_PAGE + 1L) : OptionalLong.empty());
        final var began = this.nanos.get();
        if (get) {
            this.pages.get(mirror(one), "demo", () -> {
                this.nanos.addAndGet(TIME / 2);
                return answer;
            });
        } else {
            final var taken = this.pages.now();
            this.nanos.addAndGet(TIME / 2);
            try (var passed = this.pages.keeping(mirror(one), "demo", taken, answer)) {
                passed.readAllBytes();
            }
        }

        this.nanos.set(began + TIME - 1);
        assertEquals(what, this.kept("demo"));
        this.nanos.incrementAndGet();
        assertEquals("", this.kept("demo"));
    }

    @Test
    void givesPageThatTookTheMinuteToThoseWhoWaitAndKeepsNothing() throws Exception {
        final var release = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var calls = this.gettingTwice(requests, release);
        this.nanos.addAndGet(TIME);

        release.complete(null);

        assertEquals("page", text(calls.getFirst().result().get()));
        assertEquals("page", text(calls.getLast().result().get()));
        assertEquals("", this.kept("demo"));
    }

    @Test
    void keepsNothingOfBodyThatIsPassedOnForTheMinute() throws IOException {
        final var began = this.pages.now();
        this.nanos.addAndGet(TIME);

        try (var passed = this.pages.keeping(mirror(one), "demo", began, answer("page"))) {
            assertEquals("page", new String(passed.readAllBytes(), US_ASCII));
        }

        assertEquals("", this.kept("demo"));
    }

    @Test
    void keepsTheNewerPageWhenAnOlderReadingEnds() throws Exception {
        final var release = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var first = this.getting(requests, release, "older");
        await(() -> requests.get() == 1);
        this.nanos.incrementAndGet();
        this.pass("demo", "newer");

        release.complete(null);

        assertEquals("older", text(first.result().get()));
        assertEquals("newer", this.kept("demo"));
    }

    @Test
    void keepsTheNewerPageWhenAnOlderBodyEnds() throws IOException {
        try (var older = this.keeping("demo", answer("older"))) {
            this.nanos.incrementAndGet();
            this.pass("demo", "newer");

            older.readAllBytes();
        }

        assertEquals("newer", this.kept("demo"));
    }

    @Test
    void displacesThePageOfAnotherMirror() throws IOException {
        this.pass("demo", "of one");
        this.nanos.incrementAndGet();

        assertEquals("of two", text(this.pages.get(mirror(two), "demo", () -> answer("of two"))));

        assertEquals("of two", this.kept(two, "demo"));
        assertEquals("of one, anew", text(this.get("demo", answer("of one, anew"))));
    }

    @Test
    void joinsNoReadingThatBeganBeforeTheKeptPageOfAnotherMirror() throws Exception {
        final var release = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var first = this.getting(requests, release, "older");
        await(() -> requests.get() == 1);
        this.nanos.incrementAndGet();
        this.pages.get(mirror(two), "demo", () -> answer("of two"));

        assertEquals("anew", text(this.get("demo", answer("anew"))));

        release.complete(null);
        assertEquals("older", text(first.result().get()));
        assertEquals("anew", this.kept("demo"));
    }

    @Test
    void joinsReadingThatBeganAfterTheKeptPageOfAnotherMirror() throws Exception {
        this.pages.get(mirror(two), "demo", () -> answer("of two"));
        this.nanos.incrementAndGet();
        final var release = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var calls = this.gettingTwice(requests, release);

        release.complete(null);

        assertSame(calls.getFirst().result().get().orElseThrow(), calls.getLast().result().get().orElseThrow());
        assertEquals(1, requests.get());
    }

    /** The reading that was replaced ends or fails while the new one runs, which stays the one to join. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void joinsNoReadingThatIsOneMinuteOld(final boolean fails) throws Exception {
        final var releaseOld = new CompletableFuture<Void>();
        final var releaseNew = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var old = this.getting(requests, releaseOld, "old");
        await(() -> requests.get() == 1);
        this.nanos.addAndGet(TIME - 1);
        final var joinedOld = this.getting(requests, releaseNew, "unused");
        awaitJoined(joinedOld.thread());
        this.nanos.incrementAndGet();
        final var fresh = this.getting(requests, releaseNew, "new");
        await(() -> requests.get() == 2);

        final var failure = new IOException("refused");
        if (fails) {
            releaseOld.completeExceptionally(failure);
        } else {
            releaseOld.complete(null);
        }

        for (final var call : List.of(old, joinedOld)) {
            if (fails) {
                assertSame(failure, assertThrows(ExecutionException.class, call.result()::get).getCause());
            } else {
                assertEquals("old", text(call.result().get()));
            }
        }
        final var joinedNew = this.getting(requests, releaseNew, "unused");
        awaitJoined(joinedNew.thread());
        releaseNew.complete(null);
        assertEquals("new", text(fresh.result().get()));
        assertEquals("new", text(joinedNew.result().get()));
        assertEquals(2, requests.get());
        assertEquals("new", this.kept("demo"));
    }

    @Test
    void readsOnceForAllWhoNeedThePage() throws Exception {
        final var release = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var first = this.getting(requests, release, "page");
        await(() -> requests.get() == 1);
        final var second = this.getting(requests, release, "another");
        awaitJoined(second.thread());
        // Another project is not held up.
        assertEquals("other", new String(this.get("b", answer("other")).orElseThrow().open().readAllBytes(), US_ASCII));

        release.complete(null);

        assertSame(first.result().get().orElseThrow(), second.result().get().orElseThrow());
        assertEquals(1, requests.get());
        assertEquals("page", this.kept("demo"));
    }

    @Test
    void usesKeptPageBeforeOneThatIsBeingRead() throws Exception {
        final var release = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var first = this.getting(requests, release, "being read");
        await(() -> requests.get() == 1);
        this.pass("demo", "kept");

        assertEquals("kept", this.kept("demo"));
        release.complete(null);
        first.result().get();
        assertEquals("being read", this.kept("demo"));
    }

    private static List<Throwable> failures() {
        return List.of(new IOException("refused"), new IllegalStateException("a bug"), new LinkageError("broken"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void sharesTheFailureAndAsksAnew(final Throwable failure) throws Exception {
        final var release = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var first = this.getting(requests, release, "unused");
        await(() -> requests.get() == 1);
        final var second = this.getting(requests, release, "unused");
        awaitJoined(second.thread());

        release.completeExceptionally(failure);

        for (final var call : List.of(first, second)) {
            assertSame(failure, assertThrows(ExecutionException.class, call.result()::get).getCause());
        }
        assertEquals("", this.kept("demo"));
        assertTrue(this.get("demo", answer("page")).isPresent());
        assertEquals("page", this.kept("demo"));
    }

    @Test
    void endsTheWaitOfInterruptedThreadOnly() throws Exception {
        final var release = new CompletableFuture<Void>();
        final var requests = new AtomicInteger();
        final var first = this.getting(requests, release, "page");
        await(() -> requests.get() == 1);
        final var other = this.getting(requests, release, "unused");
        awaitJoined(other.thread());
        final var interrupted = this.getting(requests, release, "unused");
        awaitJoined(interrupted.thread());

        interrupted.thread().interrupt();

        final var thrown =
                Objects.requireNonNull(assertThrows(ExecutionException.class, interrupted.result()::get).getCause());
        assertEquals(InterruptedIOException.class, thrown.getClass());
        assertEquals("Interrupted while waiting for a page", thrown.getMessage());
        release.complete(null);
        assertSame(first.result().get().orElseThrow(), other.result().get().orElseThrow());
        assertEquals(1, requests.get());
    }

    /** A call of {@link RecentPages#get} on a thread of its own. */
    private record Call(Thread thread, FutureTask<Optional<RecentPages.Page>> result) {
    }

    /** Two calls that need the page at once, the second of which has joined the reading of the first. */
    private List<Call> gettingTwice(final AtomicInteger requests, final CompletableFuture<Void> release) {
        final var first = this.getting(requests, release, "page");
        await(() -> requests.get() == 1);
        final var second = this.getting(requests, release, "unused");
        awaitJoined(second.thread());
        return List.of(first, second);
    }

    /** Asks for the page of {@code demo}, with a request that is counted and held. */
    @SuppressWarnings("PMD.PreserveStackTrace") // the cause itself is thrown, so that its type stays
    private Call getting(final AtomicInteger requests, final CompletableFuture<Void> release, final String text) {
        final var result = new FutureTask<>(() -> this.pages.get(mirror(one), "demo", () -> {
            requests.incrementAndGet();
            try {
                release.join();
            } catch (final CompletionException e) {
                final var cause = Objects.requireNonNull(e.getCause());
                switch (cause) {
                    case final IOException failure -> throw failure;
                    case final Error error -> throw error;
                    default -> throw (RuntimeException) cause;
                }
            }
            return answer(text);
        }));
        return new Call(Thread.ofVirtual().start(result), result);
    }

    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void keepsPageUpToTheLargest(final boolean get, final boolean declared) throws IOException {
        final var content = new byte[RecentPages.MAX_PAGE];
        content[content.length - 1] = 1;
        final var answer = answer(new Body(content), length(declared, content.length));

        if (get) {
            assertArrayEquals(content, this.get("demo", answer).orElseThrow().open().readAllBytes());
        } else {
            assertArrayEquals(content, this.pass("demo", answer));
        }

        assertArrayEquals(content, this.get("demo", answer("another")).orElseThrow().open().readAllBytes());
    }

    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void remembersPageThatIsTooLarge(final boolean get, final boolean declared) throws IOException {
        // A page that is kept would be used; one that is passed on takes its place.
        if (!get) {
            this.pass("demo", "older");
        }
        final var content = new byte[RecentPages.MAX_PAGE + 1];
        content[content.length - 1] = 1;
        final var body = new Body(content);
        final var answer = answer(body, length(declared, content.length));

        if (get) {
            assertEquals(Optional.empty(), this.get("demo", answer));
            assertTrue(body.closed);
            assertEquals(!declared, body.read);
        } else {
            assertArrayEquals(content, this.pass("demo", answer));
        }

        assertEquals("too large", this.kept("demo"));
    }

    @Test
    void remembersDeclaredLengthThatIsTooLargeWithoutReading() throws IOException {
        final var body = new Body(new byte[0]);

        this.keeping("demo", answer(body, OptionalLong.of(RecentPages.MAX_PAGE + 1L)));

        assertFalse(body.read);
        assertEquals("too large", this.kept("demo"));
    }

    @Test
    void readsPageThatIsTooLargeNoFurther() throws IOException {
        final var body = new Body(new byte[RecentPages.MAX_PAGE + (128 << 10)]);

        assertEquals(Optional.empty(), this.get("demo", answer(body, OptionalLong.empty())));

        assertTrue(body.available() > 64 << 10);
    }

    /** Room for the declared lengths of all of these would be 16 GiB. */
    @Test
    void allocatesNothingForDeclaredLength() throws IOException {
        final var open = new ArrayList<InputStream>();

        for (var number = 0; number < MOST; number++) {
            open.add(this.keeping("p" + number, answer(new Body(new byte[0]), OptionalLong.of(RecentPages.MAX_PAGE))));
        }

        for (final var body : open) {
            body.close();
        }
        assertEquals(MOST, open.size());
    }

    /** Reads of one byte, and reads that end before, at and after the edge of a block of 64 KiB. */
    @ParameterizedTest
    @CsvSource({ "true, 1, 196613", "false, 1, 196613", "true, 8191, 196613", "false, 65535, 196613",
            "false, 65537, 196613", "true, 65536, 131072", "false, 65536, 131072", "true, 1, 0" })
    void putsPageTogetherFromItsReads(final boolean get, final int most, final int size) throws IOException {
        final var content = new byte[size];
        for (var i = 0; i < size; i++) {
            content[i] = (byte) (i % 251);
        }
        final Body body = new Body(content) {
            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                return super.read(buffer, offset, Math.min(length, most));
            }
        };
        final var answer = answer(body, OptionalLong.empty());

        if (get) {
            this.get("demo", answer);
        } else if (most == 1) {
            try (var passed = this.keeping("demo", answer)) {
                for (final var expected : content) {
                    assertEquals(Byte.toUnsignedInt(expected), passed.read());
                }
                assertEquals(-1, passed.read());
            }
        } else {
            try (var passed = this.keeping("demo", answer)) {
                final var buffer = new byte[most];
                while (passed.read(buffer) >= 0) {
                    assertFalse(body.closed);
                }
            }
        }

        assertArrayEquals(content, this.get("demo", answer("another")).orElseThrow().open().readAllBytes());
    }

    /** Though the one before it and the one after it stay. */
    @Test
    void removesExpiredEntryWhereverItIs() throws IOException {
        this.pass("first", "page");
        final var earlier = this.pages.now() - TIME / 2;
        try (var passed = this.pages.keeping(mirror(one), "middle", earlier, answer("page"))) {
            passed.readAllBytes();
        }
        this.pass("last", "page");

        this.nanos.addAndGet(TIME / 2);

        assertEquals("", this.kept("middle"));
        assertEquals("page", this.kept("first"));
        assertEquals("page", this.kept("last"));
    }

    @Test
    void keepsNothingOfBodyThatIsCutOff() throws IOException {
        this.pass("demo", "older");
        final var passed = new Body("page".getBytes(US_ASCII));
        passed.failing = true;
        final var asked = new Body("page".getBytes(US_ASCII));
        asked.failing = true;

        try (var body = this.keeping("demo", answer(passed, OptionalLong.empty()))) {
            assertThrows(IOException.class, body::readAllBytes);
            // Not even if the body then says that it ended.
            passed.failing = false;
            assertEquals(-1, body.read());
        }
        assertThrows(IOException.class, () -> this.get("other", answer(asked, OptionalLong.empty())));

        assertTrue(passed.closed);
        assertTrue(asked.closed);
        assertEquals("older", this.kept("demo"));
        assertEquals("", this.kept("other"));
    }

    @Test
    void keepsNothingOfBodyThatIsClosedEarly() throws IOException {
        this.pass("demo", "older");
        final var body = new Body("page".getBytes(US_ASCII));

        final var passed = this.keeping("demo", answer(body, OptionalLong.empty()));
        assertEquals(4, passed.read(new byte[10]));
        passed.close();
        assertTrue(body.closed);
        assertEquals(-1, passed.read());

        assertEquals("older", this.kept("demo"));
    }

    @Test
    void takesTheNewerPageInPlaceOfTheOlder() throws IOException {
        this.pass("demo", "older");
        this.nanos.addAndGet(TIME - 1);
        this.pass("demo", "newer");

        this.nanos.addAndGet(TIME - 1);

        assertEquals("newer", this.kept("demo"));
    }

    @Test
    void keepsMirrorsAndProjectsApart() throws IOException {
        this.pass("a", "of a");
        this.pass("b", "of b");

        assertEquals("of a", this.kept("a"));
        assertEquals("of b", this.kept("b"));
        assertEquals("", this.kept(two, "a"));
    }

    /** Each counts as 64 KiB at least, a page that is too large too. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void countsEveryEntryAsAtLeast64KiB(final boolean large) throws IOException {
        for (var number = 0; number < MOST; number++) {
            this.pass("p" + number, answer(new Body(new byte[] { 'x' }),
                    large ? OptionalLong.of(RecentPages.MAX_PAGE + 1L) : OptionalLong.empty()));
        }
        final var entry = large ? "too large" : "x";
        assertEquals(entry, this.kept("p0"));

        this.pass("last", "page");

        assertEquals("", this.kept("p0"));
        assertEquals(entry, this.kept("p1"));
        assertEquals("page", this.kept("last"));
    }

    @Test
    void dropsTheOneKeptFirstBeyondTheTotal() throws IOException {
        final var largest = new byte[RecentPages.MAX_PAGE];
        this.pass("large", answer(new Body(largest), OptionalLong.empty()));
        // What the largest page leaves room for.
        final var rest = (int) ((KEPT - RecentPages.MAX_PAGE) / (64 << 10));
        for (var number = 0; number < rest; number++) {
            this.pass("p" + number, "page");
        }
        // Replaced, it does not count twice, and is the newest.
        this.pass("large", answer(new Body(largest), OptionalLong.empty()));
        assertEquals("page", this.kept("p0"));

        this.pass("one more", "page");

        assertEquals("", this.kept("p0"));
        assertEquals("page", this.kept("p1"));
        assertEquals(RecentPages.MAX_PAGE,
                this.get("large", answer("another")).orElseThrow().open().readAllBytes().length);
    }

    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void keepsPageOfExactlyTheSmallerTotal(final boolean get, final boolean declared) throws IOException {
        this.pages = new RecentPages(SMALL, this.nanos::get);
        final var content = new byte[SMALL];
        content[content.length - 1] = 1;
        final var answer = answer(new Body(content), length(declared, content.length));

        if (get) {
            this.get("demo", answer);
        } else {
            this.pass("demo", answer);
        }

        assertArrayEquals(content, this.get("demo", answer("another")).orElseThrow().open().readAllBytes());
    }

    /** It would push out every other page and then itself. */
    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void takesPageAboveTheSmallerTotalForTooLarge(final boolean get, final boolean declared) throws IOException {
        this.pages = new RecentPages(SMALL, this.nanos::get);
        this.pass("before", "page");
        final var content = new byte[SMALL + 1];
        final var body = new Body(content);
        final var answer = answer(body, length(declared, content.length));

        if (get) {
            assertEquals(Optional.empty(), this.get("demo", answer));
            assertEquals(!declared, body.read);
        } else {
            assertArrayEquals(content, this.pass("demo", answer));
        }

        assertEquals("too large", this.kept("demo"));
        assertEquals("page", this.kept("before"));
    }

    @Test
    void dropsTheOneKeptFirstBeyondTheSmallerTotal() throws IOException {
        this.pages = new RecentPages(SMALL, this.nanos::get);
        for (var number = 0; number < SMALL / (64 << 10); number++) {
            this.pass("p" + number, "page");
        }
        assertEquals("page", this.kept("p0"));

        this.pass("one more", "page");

        assertEquals("", this.kept("p0"));
        assertEquals("page", this.kept("p1"));
    }
}
