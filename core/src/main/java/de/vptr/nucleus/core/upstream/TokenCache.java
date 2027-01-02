package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.SequencedMap;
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
    private final SequencedMap<String, Entry> entries = new LinkedHashMap<>();

    TokenCache(final Source source, final LongSupplier nanoClock) {
        this.source = source;
        this.nanoClock = nanoClock;
    }

    /** A token of this scope that was fetched and has time left. It waits for no fetch. */
    synchronized Optional<Secret> cached(final String scope) {
        return Optional.ofNullable(this.entries.get(scope))
                .flatMap(entry -> entry.fetch.result().filter(entry::hasTime)).map(TokenService.Token::secret);
    }

    /**
     * A token of this scope for this challenge, other than the refused one: the one that is cached, the one that is
     * being fetched, or a new one.
     *
     * @param refused
     *            the cached token that the registry has just refused, if the request had one
     * @throws InterruptedIOException
     *             if this thread is interrupted while it waits for the fetch of another; it stays interrupted
     * @throws IOException
     *             what {@link Source#fetch} threw, the same for all who waited for it
     */
    Secret get(final String scope, final Challenge challenge, final Optional<Secret> refused) throws IOException {
        final Entry entry;
        synchronized (this) {
            var found = this.entries.get(scope);
            if (found == null || !found.serves(challenge, refused)) {
                found = new Entry(scope, challenge);
                this.entries.putLast(scope, found);
                if (this.entries.size() > MAX) {
                    this.entries.pollFirstEntry();
                }
            }
            entry = found;
        }
        return entry.fetch.get("Interrupted while waiting for a token").secret();
    }

    private synchronized void drop(final String scope, final Entry entry) {
        // Not an entry that has taken its place.
        this.entries.remove(scope, entry);
    }

    /** One fetch and what its token depends on. */
    private final class Entry {

        private final Challenge challenge;
        /** Taken before the request, so that the token is not used longer than its service says. */
        private final long since = TokenCache.this.nanoClock.getAsLong();
        private final SharedFetch<TokenService.Token> fetch;

        private Entry(final String scope, final Challenge challenge) {
            this.challenge = challenge;
            this.fetch = new SharedFetch<>(() -> TokenCache.this.source.fetch(challenge, scope),
                    () -> TokenCache.this.drop(scope, this));
        }

        private boolean hasTime(final TokenService.Token token) {
            return TokenCache.this.nanoClock.getAsLong() - this.since < token.lifetime().toNanos();
        }

        /** A fetch that has no result yet is running or about to: a failed one is not among the entries. */
        @SuppressWarnings("PMD.CompareObjectsWithEquals") // the very instance: the same text may be fetched again
        private boolean serves(final Challenge asked, final Optional<Secret> refused) {
            return this.challenge.equals(asked) && this.fetch.result()
                    .map(token -> this.hasTime(token) && refused.filter(old -> old == token.secret()).isEmpty())
                    .orElse(true);
        }
    }
}
