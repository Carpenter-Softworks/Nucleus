package de.vptr.nucleus.core.store;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
 * @param embedded
 *            the SHA-256 of other content that this content carries inside itself and that clients use without asking
 *            for it
 */
public record CacheEntry(Digest sha256, long size, Verification verification, Optional<String> contentType,
        Instant fetchedAt, Optional<Digest> embedded) {

    /** Checks the digests' algorithm and the size, and cuts the time to seconds, which every index keeps. */
    public CacheEntry {
        if (sha256.algorithm() != DigestAlgorithm.SHA256
                || embedded.filter(digest -> digest.algorithm() != DigestAlgorithm.SHA256).isPresent() || size < 0) {
            throw new IllegalArgumentException("A cache entry needs sha256 digests and a non-negative size, not "
                    + sha256 + ", " + embedded + " and " + size);
        }
        fetchedAt = fetchedAt.truncatedTo(ChronoUnit.SECONDS);
    }

    /** An entry for content that embeds nothing. */
    public CacheEntry(final Digest sha256, final long size, final Verification verification,
            final Optional<String> contentType, final Instant fetchedAt) {
        this(sha256, size, verification, contentType, fetchedAt, Optional.empty());
    }

    /** The content's own digest and the embedded one, which are what digest rules are compared with. */
    public Set<Digest> digests() {
        return digests(this.sha256, this.embedded);
    }

    static Set<Digest> digests(final Digest sha256, final Optional<Digest> embedded) {
        return Stream.concat(Stream.of(sha256), embedded.stream()).collect(Collectors.toUnmodifiableSet());
    }
}
