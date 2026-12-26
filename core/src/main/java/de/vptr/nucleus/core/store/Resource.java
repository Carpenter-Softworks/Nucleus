package de.vptr.nucleus.core.store;

import java.util.Optional;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.Verification;

/**
 * A resource to cache, and what its content must satisfy.
 *
 * @param key
 *            identifies the resource
 * @param freshness
 *            how long content that can change counts as current. Adapters pass the repository's freshness for what can
 *            change, such as an index or a tag. Empty means that the content never changes. Which of the two it is has
 *            to follow from the path alone: content that was stored as changing and is asked for as immutable later is
 *            served from that copy, whatever its age, and its first use is recorded only at the next fetch (ADR-29)
 * @param minimum
 *            the lowest verification level accepted: {@link Verification#VERIFIED} refuses content without a strong
 *            digest, {@link Verification#UNVERIFIED} accepts content without any
 */
public record Resource(ResourceKey key, Optional<Freshness> freshness, Verification minimum) {

    /**
     * Whether the content never changes: the first content accepted for this repository and path is then the only one
     * ever accepted; see {@link CacheIndex#claimFirstUse}.
     */
    public boolean immutable() {
        return this.freshness.isEmpty();
    }
}
