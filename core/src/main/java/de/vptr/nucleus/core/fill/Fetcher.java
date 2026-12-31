package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Freshness.Currency;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.DeniedException;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StagedBlob;
import de.vptr.nucleus.core.store.StoreFullException;
import de.vptr.nucleus.core.store.StoredBlob;
import de.vptr.nucleus.core.upstream.BrokenBodyException;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

/**
 * The work of a fill, done on its thread: from the upstream into the store, within the {@link FillLimits}. Where the
 * upstream fails for a passing reason, or what it sent with a 200 is refused, a stored copy that is stale stands in
 * (ADR-23). A copy that a deny rule names never does: the fill is refused instead (ADR-24).
 */
final class Fetcher {

    private static final int CHUNK = 64 * 1024;

    private final BlobStore store;
    private final FillLimits limits;
    private final AdmissionGate gate;
    private final FillListener listener;
    private final LongSupplier nanoClock;
    /** What the first mirror said that it does not have, unless {@link FillException#atFallback}: not asked again. */
    private final RecentPaths missing;
    /**
     * Where a refresh ended in refused content and a stale copy stood in: such a copy is served without asking, or the
     * same content would be downloaded and refused for each request.
     */
    private final RecentPaths refusedPaths;
    private final RefreshPauses pauses;

    Fetcher(final BlobStore store, final FillLimits limits, final FillListener listener, final LongSupplier nanoClock) {
        this.store = store;
        this.limits = limits;
        this.gate = new AdmissionGate(limits);
        this.listener = listener;
        this.nanoClock = nanoClock;
        this.missing = new RecentPaths(nanoClock);
        this.refusedPaths = new RecentPaths(nanoClock);
        this.pauses = new RefreshPauses(nanoClock);
    }

    /** The stored content, if there is some and its age allows what is asked for. */
    static Optional<StoredBlob> ofCurrency(final Optional<StoredBlob> stored, final Currency currency) {
        return stored.filter(blob -> blob.currency() == currency);
    }

    /**
     * Returns the published content, fetching it unless it is stored and current: the request that started this fill
     * may have looked for it just before an earlier fill published it. The result is the stored copy, although it is
     * not current, if the upstream is not to be asked, or if the refresh fails for a passing reason or in refused
     * content. If the fill ends at the upstream's head, because no request ever wanted the content, this returns it as
     * {@link Arriving}, which only describes it.
     *
     * @throws FillException
     *             with {@link Reason#DENIED} for whatever the deny rules refuse, among its other reasons
     */
    Content provide(final Fill fill, final Resource resource, final String client, final ContentSource source)
            throws IOException {
        // Once around everything, so that no refusal of the store leaves a fill in another form.
        try {
            return this.lookUpOrRefresh(fill, resource, client, source);
        } catch (final DeniedException e) {
            throw FillException.denied(e);
        }
    }

    /** Refuses a stored copy that a deny rule names. The cause is why no new content takes its place, for the log. */
    private static void refuseDenied(final Optional<StoredBlob> stored, final IOException cause)
            throws DeniedException {
        final var denied = ofCurrency(stored, Currency.DENIED);
        if (denied.isPresent()) {
            final var refusal = new DeniedException(denied.get().entry().sha256().toString());
            refusal.initCause(cause);
            throw refusal;
        }
    }

    private Content lookUpOrRefresh(final Fill fill, final Resource resource, final String client,
            final ContentSource source) throws IOException {
        final var stored = this.store.find(resource);
        final var current = ofCurrency(stored, Currency.CURRENT);
        if (current.isPresent()) {
            return new Published(current.get());
        }
        if (this.missing.contains(resource.key())) {
            // Without asking, and so without remembering it anew.
            final var answer = FillException.notFound("The upstream said that there is no such content");
            final var kept = stored.filter(_ -> keepsRemoved(resource));
            refuseDenied(kept, answer);
            return new Published(kept.orElseThrow(() -> answer));
        }
        final var unasked = ofCurrency(stored, Currency.STALE).filter(
                _ -> this.pauses.isPaused(resource.key().repository()) || this.refusedPaths.contains(resource.key()));
        return unasked.isPresent() ? new Published(unasked.get())
                : this.refresh(fill, resource, client, source, stored);
    }

    /** The fills that have a place. */
    int runningFills() {
        return this.gate.running();
    }

    /** Lets fills that wait for a place see that they are no longer wanted. */
    void wakeWaitingFills() {
        this.gate.wake();
    }

    /** Fetches the content and decides what a failure leaves. */
    private Content refresh(final Fill fill, final Resource resource, final String client, final ContentSource source,
            final Optional<StoredBlob> stored) throws IOException {
        final var stale = ofCurrency(stored, Currency.STALE);
        try {
            return this.admit(fill, resource, client, source, stale);
        } catch (final GivenUpException e) {
            // Its requests left with the copy, so nobody else would hear that it was not refreshed. A copy that was not
            // due yet is not logged: a client could fill the log by coming and going.
            if (stale.isPresent() && fill.isFallbackDue()) {
                this.listener.stale(resource.key(), stale.get().entry().fetchedAt(),
                        new FillException("There was no place for the refresh before the stored copy was due"));
            }
            throw e;
        } catch (final UpstreamUnavailableException | BrokenBodyException e) {
            return this.standIn(resource, stored, e);
        } catch (final RefusedContentException e) {
            final var copy = this.standIn(resource, stored, e);
            // Only once a copy stood in: clients choose the paths that have none.
            this.refusedPaths.add(resource.key());
            return copy;
        } catch (final FillException e) {
            return this.refused(resource, stored, e);
        }
    }

    private Content refused(final Resource resource, final Optional<StoredBlob> stored, final FillException refusal)
            throws IOException {
        // No place or no room here, or an answer that does not say that it is gone, as that of a later mirror.
        if (refusal.reason() == Reason.BUSY || refusal.atFallback()) {
            return this.standIn(resource, stored, refusal);
        }
        if (refusal.reason() != Reason.NOT_FOUND) {
            throw refusal;
        }
        return this.gone(resource, stored, refusal);
    }

    /**
     * The stored copy, if there was a stale one when the fill started and one can still stand in. A denied copy is
     * refused instead. An index that cannot be read ends the fill in place of the cause.
     */
    private Content standIn(final Resource resource, final Optional<StoredBlob> stored, final IOException cause)
            throws IOException {
        // First: without a stale copy, readers may already have some of the new content. Such a fill must never end in
        // a copy, or they would be given bytes that are not verified.
        if (ofCurrency(stored, Currency.STALE).isEmpty()) {
            refuseDenied(stored, cause);
            throw cause;
        }
        // Looked up again: making room for the new content can have evicted it, and it can have expired.
        final var copy = this.store.find(resource)
                .filter(blob -> Set.of(Currency.CURRENT, Currency.STALE).contains(blob.currency()))
                .orElseThrow(() -> cause);
        this.listener.stale(resource.key(), copy.entry().fetchedAt(), cause);
        return new Published(copy);
    }

    /** What the first mirror's word that there is no such content leaves of a stored copy of any age. */
    private Content gone(final Resource resource, final Optional<StoredBlob> stored, final FillException answer)
            throws IOException {
        final var key = resource.key();
        final var kept = stored.filter(_ -> keepsRemoved(resource));
        // Before anything is remembered or told: if the entry stays, the fill has failed.
        if (stored.isPresent() && kept.isEmpty()) {
            try {
                this.store.forget(key);
            } catch (final IOException e) {
                // A plain failure, since one that says not found would not be logged.
                throw new IOException("The upstream says that this content is gone, but its entry could not be removed",
                        e);
            }
        }
        this.missing.add(key);
        if (stored.isPresent()) {
            this.listener.gone(key, kept.isPresent(), answer);
        }
        refuseDenied(kept, answer);
        return new Published(kept.orElseThrow(() -> answer));
    }

    private static boolean keepsRemoved(final Resource resource) {
        return resource.freshness().filter(Freshness::keepRemoved).isPresent();
    }

    private Content admit(final Fill fill, final Resource resource, final String client, final ContentSource source,
            final Optional<StoredBlob> stale) throws IOException {
        this.gate.enter(client, resource.key().upstream(), fill::giveUpIfUnwatched);
        try {
            // The try after a pause is claimed only with a place, so that a fill without one does not use it up.
            if (stale.isPresent() && !this.pauses.mayRefresh(resource.key().repository())) {
                return new Published(stale.get());
            }
            // A refresh that can still end in the stale copy shows nobody any of the new content before it is whole.
            return this.fetch(fill, resource, source, stale);
        } catch (final StoreFullException e) {
            // Room may come back, so the clients are told to try again, unlike for content that can never fit.
            throw new FillException(Reason.BUSY, "No room in the store", e);
        } finally {
            this.gate.leave(client, resource.key().upstream());
        }
    }

    private Content fetch(final Fill fill, final Resource resource, final ContentSource source,
            final Optional<StoredBlob> stale) throws IOException {
        final var start = this.nanoClock.getAsLong();
        try (var response = this.ask(resource.key().repository(), source, stale.isPresent());
                var staged = this.store.stage(resource, response.advertised())) {
            if (response.length().orElse(0) < 0) {
                throw new RefusedContentException("The upstream declared a length of " + response.length().getAsLong()
                        + " bytes, which is below zero");
            }
            // A method of its own: JaCoCo does not see through a try with resources that has two returns.
            return this.receive(resource.key(), response, staged, fill, start,
                    stale.isEmpty() && !staged.mayBeDenied());
        }
    }

    /** Requests the content, which ends the repository's pause unless the upstream could not be reached. */
    private UpstreamResponse ask(final String repository, final ContentSource source, final boolean refreshesStale)
            throws IOException {
        try {
            final var response = source.fetch();
            this.pauses.answered(repository);
            return response;
        } catch (final UpstreamUnavailableException e) {
            // Clients choose what has no stale copy, and could keep up the pause with a path that always fails.
            if (refreshesStale) {
                this.pauses.unreachable(repository);
            }
            throw e;
        } catch (final IOException e) {
            this.pauses.answered(repository);
            throw e;
        }
    }

    private Content receive(final ResourceKey key, final UpstreamResponse response, final StagedBlob staged,
            final Fill fill, final long start, final boolean passOnArriving) throws IOException {
        // Before anything is described, so that content which is refused is described to nobody.
        staged.expect(response.length().orElse(0));
        // Shorter content releases nothing before its publication, and a description of it can wait for the digest.
        if (passOnArriving && response.length().orElse(0) > Arriving.HOLD_BACK) {
            final var arriving = new Arriving(staged, response.length().getAsLong(), response.contentType());
            if (fill.giveUpIfUnwanted()) {
                return arriving;
            }
            fill.arriving(arriving);
        }
        this.copy(response, staged, fill, start);
        // Before the publication, so that a body which fails here is still refused.
        response.body().close();
        final var published = new Published(staged.publish(response.contentType()));
        // Only now, since the publication can still refuse the content.
        response.laterMirror().ifPresent(host -> this.listener.fromLaterMirror(key, host));
        return published;
    }

    private void copy(final UpstreamResponse response, final StagedBlob staged, final Fill fill, final long start)
            throws IOException {
        final var declared = response.length().orElse(Long.MAX_VALUE);
        final var buffer = new byte[CHUNK];
        for (var count = response.body().read(buffer); count >= 0; count = response.body().read(buffer)) {
            if (count > declared - staged.size()) {
                throw new RefusedContentException("The upstream sent more than the " + declared + " bytes it declared");
            }
            // Before the content is passed on, so that an overdue fill begins no response that it cuts off at once.
            if (this.nanoClock.getAsLong() - start > TimeUnit.NANOSECONDS.convert(this.limits.fillDuration())) {
                throw new BrokenBodyException("The fill took longer than " + this.limits.fillDuration());
            }
            staged.write(buffer, 0, count);
            fill.advance(count, this.limits.unwatchedBytes());
        }
        if (response.length().orElse(staged.size()) != staged.size()) {
            throw new BrokenBodyException(
                    "The upstream sent " + staged.size() + " of the " + declared + " bytes it declared");
        }
    }
}
