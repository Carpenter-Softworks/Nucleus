package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.file.NoSuchFileException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.config.Freshness.Currency;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.Fill.Watcher;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.DeniedException;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.StoredBlob;

/**
 * Serves resources from the {@link BlobStore} and fills it from a {@link ContentSource} where they are missing. However
 * many requests miss a resource at once, it is fetched once, and all of them read the one growing file; requests that
 * demand different things of the content share no fill. Safe for concurrent use.
 *
 * <p>
 * Stored content that is no longer current is fetched again in the same way (ADR-23). If it is stale, not yet expired,
 * a fill that fails for a passing reason, or because what the upstream sent is refused, ends with that copy, and a
 * request that found it gets it once the fill has run for {@link FillLimits#refreshWait}, while the fill goes on. Such
 * a fill passes nothing on as it arrives. After such a refusal, stale copies of that path are served for a minute
 * without asking.
 *
 * <p>
 * The fill does not depend on the request that started it: it continues when that request ends, within
 * {@link FillLimits#unwatchedBytes}. The exception is a fill that only {@linkplain BlobRequest#describe descriptions}
 * asked for: it ends once its upstream declares more than 64 KiB, with nothing read or stored, or once all of them have
 * left, and a later request starts a new one. It goes on if one of them found a stale copy. A fill that still waits for
 * a place is given up once nobody waits for it, or reads the copy in its place, any more. No reader gets the last 64
 * KiB before the content is verified and published; {@link Content} says why that holds.
 *
 * <p>
 * Content is verified once it was checked against the digests that the upstream advertised, as {@link Digester} does,
 * and is at least at the resource's minimum level. That level can be {@link Verification#UNVERIFIED}, which asks for no
 * digest at all.
 *
 * <p>
 * A stored copy that the store's deny rules name never reaches a client, not even in place of a failed refresh. A
 * request that gets nothing else instead fails with {@link FillException.Reason#DENIED} (ADR-24).
 */
public final class CacheFills {

    private final BlobStore store;
    private final FillListener listener;
    private final Executor executor;
    private final LongSupplier nanoClock;
    private final long refreshWaitNanos;
    private final Fetcher fetcher;
    private final Quota pending;
    private final Quota readers;
    /**
     * Guards {@link #joinable} and every {@link Fill} in it, or once in it. Nothing that can block runs under it. The
     * {@link AdmissionGate} takes it while it holds its own lock, so the gate is never called while this one is held.
     */
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Resource, Fill> joinable = new HashMap<>();
    /** Made in advance: a fill that dies for want of memory must still tell its requests. */
    private final Failed died = new Failed(new IOException("The fill died of an error, which its thread reports"));

    /**
     * Sets up the fills of one store.
     *
     * @param executor
     *            runs each fill, which blocks for as long as it takes, in a thread of its own. It can refuse a fill by
     *            throwing, which fails that fill, but must run each one it accepts. An interrupt of a fill's thread
     *            ends that fill
     */
    public CacheFills(final BlobStore store, final FillLimits limits, final FillListener listener,
            final Executor executor) {
        this(store, limits, listener, executor, System::nanoTime);
    }

    CacheFills(final BlobStore store, final FillLimits limits, final FillListener listener, final Executor executor,
            final LongSupplier nanoClock) {
        this.store = store;
        this.listener = listener;
        this.executor = executor;
        this.nanoClock = nanoClock;
        this.refreshWaitNanos = TimeUnit.NANOSECONDS.convert(limits.refreshWait());
        this.fetcher = new Fetcher(store, limits, listener, nanoClock);
        this.pending = new Quota("places for pending requests", limits.pendingRequests());
        this.readers = new Quota("places for readers", limits.openReaders());
    }

    /**
     * Prepares a request for a resource, for the caller to {@link BlobRequest#open} or {@link BlobRequest#describe}
     * and, to call it off, to close. This does nothing yet and does not block.
     *
     * @param client
     *            whom to charge for the fill if this request starts it, which is logged: the name of the token that the
     *            request was let in with, or without one the client's network address without its port, after trusted
     *            proxies were evaluated. The request that starts a fill decides whose share it uses, and everyone who
     *            joins shares its refusal if there is no place, or gets the stale copy
     * @param source
     *            used only if this request starts the fill
     */
    public BlobRequest request(final Resource resource, final String client, final ContentSource source) {
        return new BlobRequest(this, resource, new BlobRequest.Origin.Cache(client, source));
    }

    /**
     * A request for content that is stored and current; empty if it would have to be fetched. This searches the index,
     * so it blocks. The request serves exactly the copy that was found: it neither starts a fill nor joins one, whose
     * failure it would share. If the copy is evicted before {@link BlobRequest#open} gets to it, that fails with
     * {@link FillException.Reason#BUSY}, which the listener hears.
     *
     * @throws FillException
     *             with {@link FillException.Reason#DENIED} if a deny rule names the resource's path, or the content of
     *             one that never changes, which the listener hears. A denied copy of content that can change is no
     *             refusal but nothing current, since the upstream may have other content by now
     * @throws IOException
     *             if the store cannot be read
     */
    public Optional<BlobRequest> stored(final Resource resource) throws IOException {
        return Fetcher.ofCurrency(this.lookUp(resource), Currency.CURRENT)
                .map(blob -> new BlobRequest(this, resource, new BlobRequest.Origin.Copy(blob)));
    }

    /** The fills that have a place among the {@link FillLimits#fills}, so not those that wait for one. */
    public int runningFills() {
        return this.fetcher.runningFills();
    }

    /**
     * Does the work of {@link BlobRequest#open}, which hears of the watcher once it can be called off. A file that is
     * gone when it is opened was evicted after it was found or published, so one more attempt follows, which misses it
     * and fetches. A request that was called off meanwhile gets none. If that file is gone too, the store is too small
     * for what is asked of it now, which the listener hears.
     */
    BlobReader serve(final Resource resource, final String client, final ContentSource source,
            final Consumer<Watcher> joined, final BooleanSupplier calledOff) throws IOException {
        for (var retried = false;; retried = true) {
            try {
                return this.attempt(resource, client, source, joined);
            } catch (final NoSuchFileException e) {
                checkWanted(calledOff, e);
                if (retried) {
                    throw this.evicted(resource, "The content was evicted twice before it was opened", e);
                }
            }
        }
    }

    /** As {@link #serve}, for a request that has its copy. There is no second attempt, which could only be a fill. */
    BlobReader serveCopy(final Resource resource, final StoredBlob blob, final Consumer<Watcher> joined,
            final BooleanSupplier calledOff) throws IOException {
        try {
            return this.readCopy(resource, blob, joined);
        } catch (final NoSuchFileException e) {
            checkWanted(calledOff, e);
            throw this.evicted(resource, "The stored content was evicted before it was opened", e);
        }
    }

    /** A request that was called off is told that, whatever it found. */
    private static void checkWanted(final BooleanSupplier calledOff, final NoSuchFileException cause)
            throws IOException {
        if (calledOff.getAsBoolean()) {
            throw (IOException) new AsynchronousCloseException().initCause(cause);
        }
    }

    /** No fill failed, so the listener hears it from here. */
    private FillException evicted(final Resource resource, final String message, final NoSuchFileException cause) {
        final var refusal = new FillException(Reason.BUSY, message, cause);
        this.listener.failed(resource.key(), refusal);
        return refusal;
    }

    /** One try at {@link #serve}, which gives back all that it took if it fails. */
    private BlobReader attempt(final Resource resource, final String client, final ContentSource source,
            final Consumer<Watcher> joined) throws IOException {
        final var stored = this.lookUp(resource);
        final var current = Fetcher.ofCurrency(stored, Currency.CURRENT);
        if (current.isPresent()) {
            return this.readCopy(resource, current.get(), joined);
        }
        final var watcher = this.join(resource, true, stored);
        try {
            this.follow(watcher, resource, client, source, joined);
            watcher.awaitBeyond(0);
            watcher.exchange(this.readers);
            return watcher.read();
        } catch (final IOException | RuntimeException | Error e) {
            watcher.close();
            throw e;
        }
    }

    /** A reader of a stored copy, which gives back all that it took if it fails. */
    private BlobReader readCopy(final Resource resource, final StoredBlob blob, final Consumer<Watcher> joined)
            throws IOException {
        final var watcher = this.watch(resource, blob);
        try {
            joined.accept(watcher);
            return watcher.read();
        } catch (final IOException | RuntimeException | Error e) {
            watcher.close();
            throw e;
        }
    }

    /** Does the work of {@link BlobRequest#describe}, as {@link #serve} does that of {@code open}. */
    Description describe(final Resource resource, final String client, final ContentSource source,
            final Consumer<Watcher> joined) throws IOException {
        final var stored = this.lookUp(resource);
        final var current = Fetcher.ofCurrency(stored, Currency.CURRENT);
        if (current.isPresent()) {
            return new Published(current.get()).description();
        }
        try (var watcher = this.join(resource, false, stored)) {
            this.follow(watcher, resource, client, source, joined);
            return watcher.awaitBeyond(-1).description();
        }
    }

    /** What a request finds stored. A refusal of the store is no fill's failure, so the listener hears it from here. */
    private Optional<StoredBlob> lookUp(final Resource resource) throws IOException {
        try {
            return this.store.find(resource);
        } catch (final DeniedException e) {
            final var refusal = FillException.denied(e);
            this.listener.failed(resource.key(), refusal);
            throw refusal;
        }
    }

    /** Starts the fill if this request has to, and only then lets the request be called off. */
    private void follow(final Watcher watcher, final Resource resource, final String client, final ContentSource source,
            final Consumer<Watcher> joined) {
        // In this order: a fill that nobody started would keep whoever joins it waiting.
        if (watcher.isFirst()) {
            this.start(watcher.fill(), resource, client, source);
        }
        joined.accept(watcher);
    }

    /** Stored content is read like that of a fill which is already over, and which nobody else shares. */
    private Watcher watch(final Resource resource, final StoredBlob blob) throws FillException {
        this.readers.take();
        // Without a copy to fall back to, nothing ever asks how long that is away.
        final var over =
                new Fill(resource, new ReentrantLock(), new HashMap<>(), this.fetcher::wakeWaitingFills, () -> 0);
        over.end(new Published(blob));
        return over.watch(this.readers, true, Optional.empty());
    }

    /**
     * Joins the fill for the resource, or makes one. The request keeps the stale copy that it found itself, not one
     * that the fill holds: a request whose copy was evicted finds none and must not be given that file again.
     */
    private Watcher join(final Resource resource, final boolean wantsContent, final Optional<StoredBlob> stored)
            throws FillException {
        final var fallback = Fetcher.ofCurrency(stored, Currency.STALE).map(Published::new);
        this.lock.lock();
        try {
            this.pending.take();
            return this.joinable.computeIfAbsent(resource, this::newFill).watch(this.pending, wantsContent, fallback);
        } finally {
            this.lock.unlock();
        }
    }

    private Fill newFill(final Resource resource) {
        final var created = this.nanoClock.getAsLong();
        return new Fill(resource, this.lock, this.joinable, this.fetcher::wakeWaitingFills,
                () -> this.refreshWaitNanos - (this.nanoClock.getAsLong() - created));
    }

    private void start(final Fill fill, final Resource resource, final String client, final ContentSource source) {
        try {
            this.executor.execute(() -> this.run(fill, resource, client, source));
        } catch (final RuntimeException | Error e) {
            FillState outcome = this.died;
            try {
                outcome = new Failed(new IOException("No thread for the fill", e));
            } finally {
                this.end(fill, outcome);
            }
        }
    }

    /** The fill has failed until it proves otherwise, so that nothing thrown here leaves its requests waiting. */
    private void run(final Fill fill, final Resource resource, final String client, final ContentSource source) {
        FillState outcome = this.died;
        try {
            outcome = this.fetcher.provide(fill, resource, client, source);
        } catch (final IOException e) {
            outcome = new Failed(e);
        } catch (final RuntimeException e) {
            // Without the exception's text, which can hold a credential.
            outcome = new Failed(new IOException("The fill died of a defect", e));
        } finally {
            this.end(fill, outcome);
        }
    }

    private void end(final Fill fill, final FillState outcome) {
        fill.end(outcome);
        // A client could fill the log by asking for content that does not exist, or by leaving.
        if (outcome instanceof Failed(final var cause) && !(cause instanceof GivenUpException
                || (cause instanceof final FillException refusal && refusal.reason() == Reason.NOT_FOUND))) {
            this.listener.failed(fill.key(), cause);
        }
    }

    // For tests:

    /**
     * Requests in {@link BlobRequest#open} or {@link BlobRequest#describe} that found nothing current and have nothing
     * to read or to return yet.
     */
    int pendingRequests() {
        return this.pending.taken();
    }

    /** Readers not closed yet. */
    int openReaders() {
        return this.readers.taken();
    }

    /** Fills that requests can join. */
    int joinableFills() {
        this.lock.lock();
        try {
            return this.joinable.size();
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Threads parked until a fill that can be joined moves on, whether in {@link BlobRequest#open},
     * {@link BlobRequest#describe} or {@link BlobReader#read}.
     */
    int waitingThreads() {
        this.lock.lock();
        try {
            return this.joinable.values().stream().mapToInt(Fill::waitingThreads).sum();
        } finally {
            this.lock.unlock();
        }
    }
}
