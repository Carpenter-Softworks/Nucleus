package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;

class CacheEntryTest {

    private static final Digest SHA256 = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));

    @Test
    void emptyContentIsAllowed() {
        assertEquals(0, new CacheEntry(SHA256, 0, Verification.VERIFIED, Optional.empty()).size());
    }

    @Test
    void negativeSizeIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new CacheEntry(SHA256, -1, Verification.VERIFIED, Optional.empty()));
    }

    @Test
    void anotherAlgorithmIsRejected() {
        final var sha512 = new Digest(DigestAlgorithm.SHA512, "00".repeat(64));
        assertThrows(IllegalArgumentException.class,
                () -> new CacheEntry(sha512, 0, Verification.VERIFIED, Optional.empty()));
    }
}
