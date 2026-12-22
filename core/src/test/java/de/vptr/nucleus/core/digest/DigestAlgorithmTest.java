package de.vptr.nucleus.core.digest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DigestAlgorithmTest {

    @Test
    void onlyTheSha2FamilyIsStrong() {
        assertEquals(List.of(DigestAlgorithm.SHA256, DigestAlgorithm.SHA384, DigestAlgorithm.SHA512),
                Arrays.stream(DigestAlgorithm.values()).filter(DigestAlgorithm::strong).toList());
    }

    @ParameterizedTest
    @CsvSource({ "md5, MD5", "sha1, SHA1", "SHA-1, SHA1", "sha256, SHA256", "Sha-384, SHA384", "SHA512, SHA512" })
    void namesIgnoreCaseAndHyphens(final String name, final DigestAlgorithm expected) {
        assertEquals(Optional.of(expected), DigestAlgorithm.named(name));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "sha", "sha3-256", "sha512/256", "blake2b" })
    void unknownNamesGiveEmpty(final String name) {
        assertEquals(Optional.empty(), DigestAlgorithm.named(name));
    }

    @Test
    void missingRuntimeAlgorithmIsReportedByName() {
        final var failure = assertThrows(IllegalStateException.class, () -> DigestAlgorithm.lookUp("SHA-0"));
        assertEquals("This Java runtime lacks the digest algorithm SHA-0", failure.getMessage());
        assertInstanceOf(NoSuchAlgorithmException.class, failure.getCause());
    }
}
