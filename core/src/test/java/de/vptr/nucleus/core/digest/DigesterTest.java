package de.vptr.nucleus.core.digest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DigesterTest {

    private static final Digest ABC_MD5 = new Digest(DigestAlgorithm.MD5, "900150983cd24fb0d6963f7d28e17f72");
    private static final Digest ABC_SHA256 =
            new Digest(DigestAlgorithm.SHA256, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    private static final Digest OTHER_MD5 = new Digest(DigestAlgorithm.MD5, "00".repeat(16));
    private static final Digest OTHER_SHA256 = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));

    /** The digester after the content "abc", fed in two pieces from the middle of a buffer. */
    private static Digester afterAbc(final Digest... advertised) {
        final var digester = new Digester(Set.of(advertised));
        final var buffer = "-abc-".getBytes(StandardCharsets.US_ASCII);
        digester.update(buffer, 1, 2);
        digester.update(buffer, 3, 1);
        return digester;
    }

    @ParameterizedTest
    @CsvSource({ "MD5, 900150983cd24fb0d6963f7d28e17f72", "SHA1, a9993e364706816aba3e25717850c26c9cd0d89d",
            "SHA256, ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            "SHA384, cb00753f45a35e8bb5a03d699ac65007272c32ab0eded163"
                    + "1a8b605a43ff5bed8086072ba1e7cc2358baeca134c825a7",
            "SHA512, ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a"
                    + "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f" })
    void knownVectorVerifiesAndGivesTheSha256(final DigestAlgorithm algorithm, final String hex) throws Exception {
        assertEquals(ABC_SHA256, afterAbc(new Digest(algorithm, hex)).verify());
    }

    @Test
    void contentWithoutAdvertisedDigestsGivesItsSha256() throws Exception {
        assertEquals(ABC_SHA256, afterAbc().verify());
    }

    @Test
    void oneMatchingValuePerAlgorithmIsEnough() throws Exception {
        assertEquals(ABC_SHA256, afterAbc(OTHER_SHA256, ABC_SHA256, ABC_MD5, OTHER_MD5).verify());
    }

    @Test
    void strongMismatchIsRefusedDespiteWeakMatch() {
        final var failure = assertThrows(UntrustedContentException.class, afterAbc(ABC_MD5, OTHER_SHA256)::verify);
        assertEquals(
                "Expected one of [" + OTHER_SHA256 + "], but the content has [" + ABC_MD5 + ", " + ABC_SHA256 + "]",
                failure.getMessage());
    }

    @Test
    void weakMismatchIsRefusedDespiteStrongMatch() {
        final var failure = assertThrows(UntrustedContentException.class, afterAbc(OTHER_MD5, ABC_SHA256)::verify);
        assertEquals("Expected one of [" + OTHER_MD5 + "], but the content has [" + ABC_MD5 + ", " + ABC_SHA256 + "]",
                failure.getMessage());
    }
}
