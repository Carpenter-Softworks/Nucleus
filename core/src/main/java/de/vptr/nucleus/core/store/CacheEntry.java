package de.vptr.nucleus.core.store;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;

/**
 * What the index records about a cached resource. A digest that is not SHA-256 or a negative size throws
 * {@link IllegalArgumentException}.
 *
 * @param sha256
 *            the content's digest, which also names its file
 * @param size
 *            the content's size in bytes
 * @param verification
 *            the level the content reached when it was fetched
 * @param contentType
 *            the media type that the upstream gave, if it is usable. The level says nothing about it. It belongs to
 *            this entry, so entries with equal content can differ in it
 * @param fetchedAt
 *            when the content was published under this entry, to the second
 */
public record CacheEntry(Digest sha256, long size, Verification verification, Optional<String> contentType,
        Instant fetchedAt) {

    /** Checks the digest's algorithm and the size, and cuts the time to seconds, which every index keeps. */
    public CacheEntry {
        if (sha256.algorithm() != DigestAlgorithm.SHA256 || size < 0) {
            throw new IllegalArgumentException(
                    "A cache entry needs a sha256 digest and a non-negative size, not " + sha256 + " and " + size);
        }
        fetchedAt = fetchedAt.truncatedTo(ChronoUnit.SECONDS);
    }
}
