package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.LongSupplier;

import de.vptr.nucleus.core.config.Secret;

/**
 * The tokens of one mirror by scope, for as long as the token service says. Requests that need the same one share one
 * fetch, its result and its failure. Clients choose the scopes, so there is a bound on how many, and the oldest goes
 * first. Safe for concurrent use.
 */
final class TokenCache {

    /** Asks for a token, as {@link TokenService#fetch} does. */
    @FunctionalInterface
    interface Source {
        TokenService.Token fetch(Challenge challenge, String scope) throws IOException;
    }

    private static final int MAX = 256;

    private final Source source;
    private final LongSupplier nanoClock;
    /** By scope, the oldest first. It holds no fetch that has failed. */
    private final SequencedMap<String, Fetch> entries = new LinkedHashMap<>();

    TokenCache(final Source source, final LongSupplier nanoClock) {
        this.source = source;
        this.nanoClock = nanoClock;
    }

    /** A token of this scope that was fetched and has time left. It waits for no fetch. */
    synchronized Optional<Secret> cached(final String scope) {
        return Optional.ofNullable(this.entries.get(scope))
                .filter(fetch -> fetch.state() == Future.State.SUCCESS && fetch.hasTime())
                .map(fetch -> fetch.resultNow().secret());
    }

    /**
     * A token of this scope for this challenge, other than the refused one: the one that is cached, the one that is
     * being fetched, or a new one, which this thread then fetches.
     *
     * @param refused
     *            the cached token that the registry has just refused, if the request had one
     * @throws InterruptedIOException
     *             if this thread is interrupted while it waits for the fetch of another; it stays interrupted
     * @throws IOException
     *             what {@link Source#fetch} threw, the same for all who waited for it
     */
    Secret get(final String scope, final Challenge challenge, final Optional<Secret> refused) throws IOException {
        final Fetch fetch;
        var mine = false;
        synchronized (this) {
            var found = this.entries.get(scope);
            if (found == null || !found.serves(challenge, refused)) {
                found = new Fetch(scope, challenge);
                mine = true;
                this.entries.putLast(scope, found);
                if (this.entries.size() > MAX) {
                    this.entries.pollFirstEntry();
                }
            }
            fetch = found;
        }
        if (mine) {
            fetch.run();
        }
        return await(fetch);
    }

    /** The token of this fetch once it is done, or what it threw. */
    @SuppressWarnings("PMD.PreserveStackTrace") // the cause itself is thrown, so that its type stays
    private static Secret await(final Fetch fetch) throws IOException {
        try {
            return fetch.get().secret();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            final var interruption = new InterruptedIOException("Interrupted while waiting for a token");
            interruption.initCause(e);
            throw interruption;
        } catch (final ExecutionException e) {
            final var cause = e.getCause();
            if (cause instanceof final IOException failure) {
                throw failure;
            }
            if (cause instanceof final Error error) {
                throw error;
            }
            throw (RuntimeException) cause;
        }
    }

    private synchronized void drop(final String scope, final Fetch fetch) {
        // Not an entry that has taken its place.
        this.entries.remove(scope, fetch);
    }

    /** One fetch and, once it is done, its token. */
    private final class Fetch extends FutureTask<TokenService.Token> {

        private final String scope;
        private final Challenge challenge;
        /** Taken before the request, so that the token is not kept longer than its service says. */
        private final long since = TokenCache.this.nanoClock.getAsLong();

        private Fetch(final String scope, final Challenge challenge) {
            super(() -> TokenCache.this.source.fetch(challenge, scope));
            this.scope = scope;
            this.challenge = challenge;
        }

        /** Takes a failed fetch out before anyone is told, so that whoever asks next tries anew. */
        @Override
        protected void setException(final Throwable failure) {
            TokenCache.this.drop(this.scope, this);
            super.setException(failure);
        }

        /** Only for a fetch that is done. */
        private boolean hasTime() {
            return TokenCache.this.nanoClock.getAsLong() - this.since < this.resultNow().lifetime().toNanos();
        }

        @SuppressWarnings("PMD.CompareObjectsWithEquals") // the very instance: the same text may be fetched again
        private boolean serves(final Challenge asked, final Optional<Secret> refused) {
            return this.challenge.equals(asked) && (!this.isDone()
                    || (this.hasTime() && refused.filter(token -> token == this.resultNow().secret()).isEmpty()));
        }
    }
}
