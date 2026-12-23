package de.vptr.nucleus.core.digest;

import java.security.MessageDigest;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Hashes content as it arrives and checks it against the digests that one source advertised: a second source's value
 * for the same algorithm would count as an alternative, not as a further check. It serves one piece of content and one
 * thread at a time.
 */
public final class Digester {

    private final Set<Digest> advertised;
    private final Map<DigestAlgorithm, MessageDigest> digests = new EnumMap<>(DigestAlgorithm.class);

    /** Prepares SHA-256 and each advertised algorithm; an empty set means there is nothing to check against. */
    public Digester(final Set<Digest> advertised) {
        this.advertised = Set.copyOf(advertised);
        this.digests.put(DigestAlgorithm.SHA256, DigestAlgorithm.SHA256.newMessageDigest());
        this.advertised
                .forEach(digest -> this.digests.computeIfAbsent(digest.algorithm(), DigestAlgorithm::newMessageDigest));
    }

    /** Adds the next bytes of the content. */
    public void update(final byte[] buffer, final int offset, final int length) {
        this.digests.values().forEach(digest -> digest.update(buffer, offset, length));
    }

    /**
     * Checks the complete content and returns its SHA-256 digest, whether or not that was advertised. Every advertised
     * algorithm is checked, weak ones included, and must match one of the values given for it. Call it once, after the
     * last {@link #update}: it resets the hashes.
     *
     * @throws UntrustedContentException
     *             if any advertised algorithm does not match
     */
    public Digest verify() throws UntrustedContentException {
        final var actual = this.digests.entrySet().stream()
                .map(entry -> Digest.ofBytes(entry.getKey(), entry.getValue().digest())).toList();
        final var expected =
                this.advertised.stream().collect(Collectors.groupingBy(Digest::algorithm, Collectors.toSet()));
        for (final var values : expected.values()) {
            if (Collections.disjoint(values, actual)) {
                // The actual digests first: the log shortens long messages.
                throw new UntrustedContentException("The content has " + actual + ", but expected one of " + values);
            }
        }
        return actual.stream().filter(digest -> digest.algorithm() == DigestAlgorithm.SHA256).findFirst().orElseThrow();
    }
}
