package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StoreLimits;

/** A cache in a directory of its own, with what a test needs to steer and observe it. */
final class TestCache implements Executor {

    static final Resource JAR = resource("a/b.jar");
    /** Limits that no test reaches. */
    static final StoreLimits ROOMY = new StoreLimits(Long.MAX_VALUE, Map.of(), 0);
    static final DenyRules NO_RULES = new DenyRules(Set.of(), Map.of());

    private final HookedIndex index;
    private final AtomicLong nanos = new AtomicLong();
    private final List<IOException> failures = new CopyOnWriteArrayList<>();
    private final List<Stale> stale = new CopyOnWriteArrayList<>();
    private final List<Removal> removals = new CopyOnWriteArrayList<>();
    private final List<LaterMirror> laterMirrors = new CopyOnWriteArrayList<>();
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private final Path root;
    private final FillLimits limits;
    private final CacheFills fills;
    private volatile Runnable beforeExecute = () -> {
    };
    private volatile Runnable afterFailure = () -> {
    };
    private volatile Runnable beforeClockRead = () -> {
    };

    /** What the listener heard of a refresh that ended in the stored copy. */
    record Stale(ResourceKey key, Instant fetchedAt, IOException cause) {
    }

    /** What the listener heard of content that was removed upstream. */
    record Removal(ResourceKey key, boolean kept, IOException cause) {
    }

    /** What the listener heard of content that a later mirror sent. */
    record LaterMirror(ResourceKey key, String host) {
    }

    /** Uses limits that no test reaches by accident. */
    TestCache(final Path root) throws IOException {
        this(root, limits(9, 99, 99, Long.MAX_VALUE));
    }

    TestCache(final Path root, final FillLimits limits) throws IOException {
        this(root, limits, ROOMY);
    }

    TestCache(final Path root, final FillLimits limits, final StoreLimits room) throws IOException {
        this(root, limits, room, NO_RULES, new HookedIndex());
    }

    private TestCache(final Path root, final FillLimits limits, final StoreLimits room, final DenyRules rules,
            final HookedIndex index) throws IOException {
        this.root = root;
        this.limits = limits;
        this.index = index;
        this.fills = new CacheFills(BlobStore.open(root, index, room, rules), limits, this.listener(), this, () -> {
            this.beforeClockRead.run();
            return this.nanos.get();
        });
    }

    /** A cache that takes over the directory and the index with these rules, as after a restart. */
    TestCache restartedWith(final DenyRules rules) throws IOException {
        return new TestCache(this.root, this.limits, ROOMY, rules, this.index);
    }

    static Resource resource(final String path) {
        return new Resource(new ResourceKey("releases", "https://upstream.example", path), Optional.empty(),
                Verification.UNVERIFIED);
    }

    /** A resource whose content can change. */
    static Resource resource(final String path, final Freshness freshness) {
        final var jar = resource(path);
        return new Resource(jar.key(), Optional.of(freshness), jar.minimum());
    }

    private FillListener listener() {
        return new FillListener() {
            @Override
            public void failed(final ResourceKey key, final IOException cause) {
                TestCache.this.failures.add(cause);
                TestCache.this.afterFailure.run();
            }

            @Override
            public void stale(final ResourceKey key, final Instant fetchedAt, final IOException cause) {
                TestCache.this.stale.add(new Stale(key, fetchedAt, cause));
            }

            @Override
            public void gone(final ResourceKey key, final boolean kept, final IOException cause) {
                TestCache.this.removals.add(new Removal(key, kept, cause));
            }

            @Override
            public void fromLaterMirror(final ResourceKey key, final String host) {
                TestCache.this.laterMirrors.add(new LaterMirror(key, host));
            }
        };
    }

    /** Limits with no wait for a place, and an hour for each fill. */
    static FillLimits limits(final int fills, final int pending, final int readers, final long unwatched) {
        return new FillLimits(fills, fills, fills, fills, pending, readers, Duration.ZERO, Duration.ofHours(1),
                unwatched, Duration.ofHours(1));
    }

    /** Limits with an hour of wait for a place, so that only the test ends one, and an hour for each fill. */
    static FillLimits queueing(final int fills, final int perClient, final int perUpstream) {
        return new FillLimits(fills, perClient, perClient, perUpstream, 99, 99, Duration.ofHours(1),
                Duration.ofHours(1), Long.MAX_VALUE, Duration.ofHours(1));
    }

    /** Parks between two looks, because a virtual thread that spins keeps the others off the only CPU. */
    static void await(final BooleanSupplier condition) {
        while (!condition.getAsBoolean()) {
            LockSupport.parkNanos(1000);
        }
    }

    /** Runs each fill on a virtual thread that this keeps track of. */
    @Override
    public void execute(final Runnable fill) {
        this.beforeExecute.run();
        final var thread =
                Thread.ofVirtual().uncaughtExceptionHandler((dead, error) -> this.errors.add(error)).unstarted(fill);
        this.threads.add(thread);
        thread.start();
    }

    /** Acts as the executor before it takes a fill; throwing refuses the fill. */
    void beforeExecute(final Runnable action) {
        this.beforeExecute = action;
    }

    /** Acts as the listener after it noted a failure. */
    void afterFailure(final Runnable action) {
        this.afterFailure = action;
    }

    /** Acts whenever a fill is about to read the clock. */
    void beforeClockRead(final Runnable action) {
        this.beforeClockRead = action;
    }

    CacheFills fills() {
        return this.fills;
    }

    HookedIndex index() {
        return this.index;
    }

    /** What the listener was told. */
    List<IOException> failures() {
        return this.failures;
    }

    List<Stale> stale() {
        return this.stale;
    }

    List<Removal> removals() {
        return this.removals;
    }

    List<LaterMirror> laterMirrors() {
        return this.laterMirrors;
    }

    /** What ended the threads of fills. */
    List<Throwable> errors() {
        return this.errors;
    }

    void passTime(final Duration time) {
        this.nanos.addAndGet(time.toNanos());
    }

    BlobReader open(final Resource resource, final ContentSource source) throws IOException {
        return this.fills.request(resource, "client", source).open();
    }

    BlobReader open(final ContentSource source) throws IOException {
        return this.open(JAR, source);
    }

    /** Opens the resource, which returns only thanks to what is fed meanwhile. */
    BlobReader open(final ContentSource source, final Runnable feeding) throws Exception {
        final var opening = new FutureTask<>(() -> this.open(source));
        Thread.ofVirtual().start(opening);
        feeding.run();
        return opening.get();
    }

    Request request(final Resource resource, final ContentSource source) {
        return new Request(() -> this.open(resource, source));
    }

    Request request(final ContentSource source) {
        return this.request(JAR, source);
    }

    FutureTask<Description> describing(final Resource resource, final ContentSource source) {
        return describing(this.fills.request(resource, "client", source));
    }

    /** A HEAD on a virtual thread of its own. */
    static FutureTask<Description> describing(final BlobRequest request) {
        final var description = new FutureTask<>(request::describe);
        Thread.ofVirtual().start(description);
        return description;
    }

    /** Waits until exactly so many threads are parked in {@code open}, {@code describe} or {@code read}. */
    void awaitParked(final int count) {
        await(() -> this.fills.waitingThreads() == count);
    }

    /** Interrupts every fill, as a stop does. */
    void interruptFills() {
        this.threads.forEach(Thread::interrupt);
    }

    /** Interrupts the fill started last, and no other. */
    void interruptLastFill() {
        this.threads.getLast().interrupt();
    }

    /** Waits until the fill started last waits for a place, the one thing a fill waits for with a time limit. */
    void awaitQueued() {
        await(() -> this.threads.getLast().getState() == Thread.State.TIMED_WAITING);
    }

    /** Waits until exactly so many fills wait for a place. */
    void awaitQueued(final int count) {
        await(() -> this.threads.stream().filter(thread -> thread.getState() == Thread.State.TIMED_WAITING)
                .count() == count);
    }

    /** Waits until the fill started last is over, while others can still run. */
    void awaitLastFillOver() throws InterruptedException {
        this.threads.getLast().join();
    }

    void awaitFillsOver() {
        for (final var thread : this.threads) {
            try {
                thread.join();
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    List<Path> filesIn(final String directory) {
        try (var files = Files.walk(this.root.resolve(directory))) {
            return files.filter(Files::isRegularFile).toList();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Checks, once every fill is over, that neither fills nor requests left anything behind. */
    void assertNothingLeft() {
        this.awaitFillsOver();
        assertEquals(0, this.fills.joinableFills(), "fills in the map");
        assertEquals(0, this.fills.pendingRequests(), "pending requests");
        assertEquals(0, this.fills.openReaders(), "open readers");
        assertEquals(List.of(), this.filesIn("staging"));
    }
}
