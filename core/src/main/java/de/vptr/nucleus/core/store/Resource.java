package de.vptr.nucleus.core.store;

import de.vptr.nucleus.core.digest.Verification;

/**
 * A resource to cache, and what its content must satisfy.
 *
 * @param key
 *            identifies the resource
 * @param immutable
 *            whether the first content accepted for this repository and path is the only one ever accepted; see
 *            {@link CacheIndex#claimFirstUse}
 * @param minimum
 *            the lowest verification level accepted: {@link Verification#VERIFIED} refuses content without a strong
 *            digest, {@link Verification#UNVERIFIED} accepts content without any
 */
public record Resource(ResourceKey key, boolean immutable, Verification minimum) {
}
