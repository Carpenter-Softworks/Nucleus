package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Freshness.Currency;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StagedBlob;
import de.vptr.nucleus.core.store.StoreFullException;
import de.vptr.nucleus.core.store.StoredBlob;
import de.vptr.nucleus.core.upstream.BrokenBodyException;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

/**
 * The work of a fill, done on its thread: from the upstream into the store, within the {@link FillLimits}. Where the
 * upstream fails for a passing reason, a stored copy that is stale stands in (ADR-23).
 */
final class Fetcher {

    private static final int CHUNK = 64 * 1024;

    private final BlobStore store;
    private final FillLimits limits;
    private final AdmissionGate gate;
    private final FillListener listener;
    private final LongSupplier nanoClock;
    private final Missing missing;
    private final RefreshPauses pauses;

    Fetcher(final BlobStore store, final FillLimits limits, final FillListener listener, final LongSupplier nanoClock) {
        this.store = store;
        this.limits = limits;
        this.gate = new AdmissionGate(limits);
        this.listener = listener;
        this.nanoClock = nanoClock;
        this.missing = new Missing(nanoClock);
        this.pauses = new RefreshPauses(nanoClock);
    }

    /** The stored content, if there is some and its age allows what is asked for. */
    static Optional<StoredBlob> ofCurrency(final Optional<StoredBlob> stored, final Currency currency) {
        return stored.filter(blob -> blob.currency() == currency);
    }

    /**
     * Returns the published content, fetching it unless it is stored and current: the request that started this fill
     * may have looked for it just before an earlier fill published it. The result is the stored copy, although it is
     * not current, if the upstream is not to be asked or the refresh fails for a passing reason. If the fill ends at
     * the upstream's head, because no request ever wanted the content, this returns it as {@link Arriving}, which only
     * describes it.
     */
    Content provide(final Fill fill, final Resource resource, final String client, final ContentSource source)
            throws IOException {
        final var stored = this.store.find(resource);
        final var current = ofCurrency(stored, Currency.CURRENT);
        if (current.isPresent()) {
            return new Published(current.get());
        }
        if (this.missing.contains(resource.key())) {
            // Without asking, and so without remembering it anew.
            return new Published(stored.filter(_ -> keepsRemoved(resource))
                    .orElseThrow(() -> FillException.notFound("The upstream said that there is no such content")));
        }
        final var paused =
                ofCurrency(stored, Currency.STALE).filter(_ -> !this.pauses.mayRefresh(resource.key().repository()));
        return paused.isPresent() ? new Published(paused.get()) : this.refresh(fill, resource, client, source, stored);
    }

    /** Lets fills that wait for a place see that they are no longer wanted. */
    void wakeWaitingFills() {
        this.gate.wake();
    }

    /** Fetches the content, tells the pauses how that went and decides what a failure leaves. */
    private Content refresh(final Fill fill, final Resource resource, final String client, final ContentSource source,
            final Optional<StoredBlob> stored) throws IOException {
        final var repository = resource.key().repository();
        final var stale = ofCurrency(stored, Currency.STALE);
        try {
            // A refresh that can still end in the stale copy shows nobody any of the new content before it is whole.
            final var content = this.admit(fill, resource, client, source, stale.isEmpty());
            this.pauses.answered(repository);
            return content;
        } catch (final GivenUpException e) {
            throw e;
        } catch (final UpstreamUnavailableException e) {
            // Clients choose what has no stale copy, and could keep up the pause with a path that always fails.
            stale.ifPresent(_ -> this.pauses.unreachable(repository));
            return this.standIn(resource.key(), stale, e);
        } catch (final BrokenBodyException e) {
            this.pauses.answered(repository);
            return this.standIn(resource.key(), stale, e);
        } catch (final FillException e) {
            return this.refused(resource, stored, e);
        } catch (final IOException e) {
            this.pauses.answered(repository);
            throw e;
        }
    }

    private Content refused(final Resource resource, final Optional<StoredBlob> stored, final FillException refusal)
            throws IOException {
        final var stale = ofCurrency(stored, Currency.STALE);
        // No place or no room here, which says nothing about the upstream.
        if (refusal.reason() == Reason.BUSY) {
            return this.standIn(resource.key(), stale, refusal);
        }
        this.pauses.answered(resource.key().repository());
        if (refusal.reason() != Reason.NOT_FOUND) {
            throw refusal;
        }
        return refusal.atFallback() ? this.standIn(resource.key(), stale, refusal)
                : this.gone(resource, stored, refusal);
    }

    private Content standIn(final ResourceKey key, final Optional<StoredBlob> stale, final IOException cause)
            throws IOException {
        if (stale.isEmpty()) {
            throw cause;
        }
        this.listener.stale(key, stale.get().entry().fetchedAt(), cause);
        return new Published(stale.get());
    }

    /** What the first mirror's word that there is no such content leaves of a stored copy of any age. */
    private Content gone(final Resource resource, final Optional<StoredBlob> stored, final FillException answer)
            throws IOException {
        final var key = resource.key();
        final var kept = stored.filter(_ -> keepsRemoved(resource));
        // Before anything is remembered or told: if the entry stays, the fill has failed.
        if (stored.isPresent() && kept.isEmpty()) {
            this.store.forget(key);
        }
        this.missing.add(key);
        if (stored.isPresent()) {
            this.listener.gone(key, kept.isPresent(), answer);
        }
        return new Published(kept.orElseThrow(() -> answer));
    }

    private static boolean keepsRemoved(final Resource resource) {
        return resource.freshness().filter(Freshness::keepRemoved).isPresent();
    }

    private Content admit(final Fill fill, final Resource resource, final String client, final ContentSource source,
            final boolean passOnArriving) throws IOException {
        this.gate.enter(client, resource.key().upstream(), fill::giveUpIfUnwatched);
        try {
            return this.fetch(fill, resource, source, passOnArriving);
        } catch (final StoreFullException e) {
            // Room may come back, so the clients are told to try again, unlike for content that can never fit.
            throw new FillException(Reason.BUSY, "No room in the store", e);
        } finally {
            this.gate.leave(client, resource.key().upstream());
        }
    }

    private Content fetch(final Fill fill, final Resource resource, final ContentSource source,
            final boolean passOnArriving) throws IOException {
        final var start = this.nanoClock.getAsLong();
        try (var response = source.fetch(); var staged = this.store.stage(resource, response.advertised())) {
            if (response.length().orElse(0) < 0) {
                throw new IOException("The upstream declared a length of " + response.length().getAsLong()
                        + " bytes, which is below zero");
            }
            // A method of its own: JaCoCo does not see through a try with resources that has two returns.
            return this.receive(response, staged, fill, start, passOnArriving);
        }
    }

    private Content receive(final UpstreamResponse response, final StagedBlob staged, final Fill fill, final long start,
            final boolean passOnArriving) throws IOException {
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
        return new Published(staged.publish(response.contentType()));
    }

    private void copy(final UpstreamResponse response, final StagedBlob staged, final Fill fill, final long start)
            throws IOException {
        final var declared = response.length().orElse(Long.MAX_VALUE);
        final var buffer = new byte[CHUNK];
        for (var count = response.body().read(buffer); count >= 0; count = response.body().read(buffer)) {
            if (count > declared - staged.size()) {
                throw new IOException("The upstream sent more than the " + declared + " bytes it declared");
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
