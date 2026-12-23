package de.vptr.nucleus.core.digest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;

import org.junit.jupiter.api.Test;

class VerificationTest {

    private static final Digest MD5 = new Digest(DigestAlgorithm.MD5, "00".repeat(16));
    private static final Digest SHA1 = new Digest(DigestAlgorithm.SHA1, "00".repeat(20));
    private static final Digest SHA512 = new Digest(DigestAlgorithm.SHA512, "00".repeat(64));

    @Test
    void theStrongestAdvertisedDigestDecides() {
        assertEquals(Verification.UNVERIFIED, Verification.of(Set.of()));
        assertEquals(Verification.CORRUPTION_CHECKED, Verification.of(Set.of(MD5, SHA1)));
        assertEquals(Verification.VERIFIED, Verification.of(Set.of(MD5, SHA512)));
    }
}
