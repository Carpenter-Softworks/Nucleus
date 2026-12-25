package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.StagedBlob;
import de.vptr.nucleus.core.store.StoreFullException;

/** The work of a fill, done on its thread: from the upstream into the store, within the {@link FillLimits}. */
final class Fetcher {

    private static final int CHUNK = 64 * 1024;

    private final BlobStore store;
    private final FillLimits limits;
    private final AdmissionGate gate;
    private final LongSupplier nanoClock;

    Fetcher(final BlobStore store, final FillLimits limits, final LongSupplier nanoClock) {
        this.store = store;
        this.limits = limits;
        this.gate = new AdmissionGate(limits);
        this.nanoClock = nanoClock;
    }

    /**
     * Returns the published content, fetching it unless it is already there: the request that started this fill may
     * have looked for it just before an earlier fill published it. If the fill ends at the upstream's head, because no
     * request ever wanted the content, this returns it as {@link Arriving}, which only describes it.
     */
    Content provide(final Fill fill, final Resource resource, final String client, final ContentSource source)
            throws IOException {
        final var stored = this.store.find(resource);
        return stored.isPresent() ? new Published(stored.get()) : this.admit(fill, resource, client, source);
    }

    /** Lets fills that wait for a place see that they are no longer wanted. */
    void wakeWaitingFills() {
        this.gate.wake();
    }

    private Content admit(final Fill fill, final Resource resource, final String client, final ContentSource source)
            throws IOException {
        this.gate.enter(client, resource.key().upstream(), fill::giveUpIfUnwatched);
        try {
            return this.fetch(fill, resource, source);
        } catch (final StoreFullException e) {
            // Room may come back, so the clients are told to try again, unlike for content that can never fit.
            throw new FillException(Reason.BUSY, "No room in the store", e);
        } finally {
            this.gate.leave(client, resource.key().upstream());
        }
    }

    private Content fetch(final Fill fill, final Resource resource, final ContentSource source) throws IOException {
        final var start = this.nanoClock.getAsLong();
        try (var response = source.fetch(); var staged = this.store.stage(resource, response.advertised())) {
            if (response.length().orElse(0) < 0) {
                throw new IOException("The upstream declared a length of " + response.length().getAsLong()
                        + " bytes, which is below zero");
            }
            // A method of its own: JaCoCo does not see through a try with resources that has two returns.
            return this.receive(response, staged, fill, start);
        }
    }

    private Content receive(final UpstreamResponse response, final StagedBlob staged, final Fill fill, final long start)
            throws IOException {
        // Shorter content releases nothing before its publication, and a description of it can wait for the digest.
        if (response.length().orElse(0) > Arriving.HOLD_BACK) {
            final var arriving = new Arriving(staged, response.length().getAsLong(), response.contentType());
            if (fill.giveUpIfUnwanted()) {
                return arriving;
            }
            fill.arriving(arriving);
        }
        // Only here: a fill that only a description asked for has ended above, and must evict nothing.
        staged.expect(response.length().orElse(0));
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
                throw new IOException("The fill took longer than " + this.limits.fillDuration());
            }
            staged.write(buffer, 0, count);
            fill.advance(count, this.limits.unwatchedBytes());
        }
        if (response.length().orElse(staged.size()) != staged.size()) {
            throw new IOException("The upstream sent " + staged.size() + " of the " + declared + " bytes it declared");
        }
    }
}
