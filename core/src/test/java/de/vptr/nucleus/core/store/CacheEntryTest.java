package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;

class CacheEntryTest {

    private static final Digest SHA256 = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));

    @Test
    void emptyContentIsAllowed() {
        assertEquals(0, new CacheEntry(SHA256, 0, Verification.VERIFIED, Optional.empty(), Instant.EPOCH).size());
    }

    @Test
    void negativeSizeIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new CacheEntry(SHA256, -1, Verification.VERIFIED, Optional.empty(), Instant.EPOCH));
    }

    @Test
    void anotherAlgorithmIsRejected() {
        final var sha512 = new Digest(DigestAlgorithm.SHA512, "00".repeat(64));
        assertThrows(IllegalArgumentException.class,
                () -> new CacheEntry(sha512, 0, Verification.VERIFIED, Optional.empty(), Instant.EPOCH));
    }

    @Test
    void embeddedDigestOfAnotherAlgorithmIsRejected() {
        final var sha512 = Optional.of(new Digest(DigestAlgorithm.SHA512, "00".repeat(64)));
        assertThrows(IllegalArgumentException.class,
                () -> new CacheEntry(SHA256, 0, Verification.VERIFIED, Optional.empty(), Instant.EPOCH, sha512));
    }

    @Test
    void digestsAreTheContentsOwnAndTheEmbeddedOne() {
        final var embedded = new Digest(DigestAlgorithm.SHA256, "11".repeat(32));
        assertEquals(Set.of(SHA256),
                new CacheEntry(SHA256, 0, Verification.VERIFIED, Optional.empty(), Instant.EPOCH).digests());
        assertEquals(Set.of(SHA256, embedded),
                new CacheEntry(SHA256, 0, Verification.VERIFIED, Optional.empty(), Instant.EPOCH, Optional.of(embedded))
                        .digests());
    }

    @Test
    void timeIsCutToSeconds() {
        final var entry = new CacheEntry(SHA256, 0, Verification.VERIFIED, Optional.empty(),
                Instant.parse("2026-01-02T03:04:05.999999999Z"));
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), entry.fetchedAt());
    }
}
