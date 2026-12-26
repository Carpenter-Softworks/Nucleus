package de.vptr.nucleus.core.config;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * How long a repository's content that can change may be served without asking the upstream again.
 *
 * @param ttl
 *            how long after it was fetched the content is current
 * @param maxStale
 *            how long after that it may stand in for a refresh that failed
 * @param keepRemoved
 *            whether the content is still served, whatever its age, while the upstream says that it is gone
 */
public record Freshness(Duration ttl, Duration maxStale, boolean keepRemoved) {

    /** A hundred years: as long as the content is stored, it is not asked for again. */
    public static final Optional<Freshness> UNTIL_EVICTED =
            Optional.of(new Freshness(Duration.ofDays(36_500), Duration.ZERO, false));

    /** What may be done with stored content. */
    public enum Currency {
        /** It can be served without asking the upstream. */
        CURRENT,
        /** It needs a refresh, and can stand in if that fails. */
        STALE,
        /** It needs a refresh, and is too old to stand in. */
        EXPIRED,
        /** A deny rule names it, so it is not served, whatever its age. {@link Freshness#at} never returns this. */
        DENIED
    }

    /** Judges content by its age. Content from the future is expired: the clock was set back, so its age is unknown. */
    public Currency at(final Instant fetchedAt, final Instant now) {
        final var age = Duration.between(fetchedAt, now);
        if (age.isNegative() || age.compareTo(this.ttl.plus(this.maxStale)) >= 0) {
            return Currency.EXPIRED;
        }
        return age.compareTo(this.ttl) < 0 ? Currency.CURRENT : Currency.STALE;
    }
}
