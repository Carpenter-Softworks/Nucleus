package de.vptr.nucleus.core.digest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DigestTest {

    private static final String MD5_HEX = "900150983cd24fb0d6963f7d28e17f72";
    private static final String SHA1_SRI = "sha1-qZk+NkcGgWq6PiVxeFDCbJzQ2J0=";
    private static final String SHA256_SRI = "sha256-ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=";
    private static final Digest SHA1 = new Digest(DigestAlgorithm.SHA1, "a9993e364706816aba3e25717850c26c9cd0d89d");
    private static final Digest SHA256 =
            new Digest(DigestAlgorithm.SHA256, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");

    @ParameterizedTest
    @ValueSource(strings = { "%s", "%s\n", "%s\r\n", "%s  a-1.jar", "%s  -", "%s\ta=b " + MD5_HEX, " \t\r\n %s",
            "SHA1(a.jar)= %s", "a.jar = %s", "a.jar =\t%s\n", "a=b.jar= %s  c" })
    void checksumFileIsRead(final String form) {
        final var expected = Optional.of(SHA1);
        assertEquals(expected, Digest.parseChecksumFile(DigestAlgorithm.SHA1, form.formatted(SHA1.hex())));
        assertEquals(expected,
                Digest.parseChecksumFile(DigestAlgorithm.SHA1, form.formatted(SHA1.hex().toUpperCase(Locale.ROOT))));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", " \n\t ", "%sg", "%s0", "0%s", "%s=", "%s-", "a.jar %s", "SHA1(a.jar) %s",
            "SHA1(a.jar)=\n%s", "a.jar\n= %s", "sha1:%s", "<!DOCTYPE html>\n<html><body>Not found</body></html>",
            "<html>\n<a href=\"/x?sha1=%s\">%s</a></html>", "<a data-sha1=\"%s\" id=abcdef>", "<meta content=%s>",
            "<html data-build=%s lang=en>" })
    void otherTextIsNoChecksumFile(final String form) {
        assertEquals(Optional.empty(), Digest.parseChecksumFile(DigestAlgorithm.SHA1, form.replace("%s", SHA1.hex())));
    }

    @Test
    void checksumFileMustHaveTheAlgorithmsLength() {
        for (final var algorithm : DigestAlgorithm.values()) {
            final var hex = "a".repeat(2 * algorithm.length());
            assertEquals(Optional.of(new Digest(algorithm, hex)), Digest.parseChecksumFile(algorithm, hex));
            assertEquals(Optional.empty(), Digest.parseChecksumFile(algorithm, hex.substring(2)));
            assertEquals(Optional.empty(), Digest.parseChecksumFile(algorithm, hex + "aa"));
        }
    }

    @Test
    void hashesContent() {
        assertEquals(SHA256, Digest.sha256Of("abc".getBytes(StandardCharsets.US_ASCII)));
    }

    /** As large as the largest checksum file, and made to be read again and again by a pattern that backtracks. */
    @ParameterizedTest
    @ValueSource(strings = { " ", "=", "= ", "a", "=a", "\n" })
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void hostileChecksumFileIsReadInLinearTime(final String piece) {
        final var text = piece.repeat(64 * 1024 / piece.length()) + "!";
        for (var i = 0; i < 20; i++) {
            assertEquals(Optional.empty(), Digest.parseChecksumFile(DigestAlgorithm.SHA512, text));
        }
    }

    @Test
    void upperCaseHexEqualsLowerCase() {
        final var digest = new Digest(DigestAlgorithm.MD5, "900150983CD24FB0D6963F7D28E17F72");
        assertEquals(new Digest(DigestAlgorithm.MD5, MD5_HEX), digest);
        assertEquals("md5:" + MD5_HEX, digest.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "900150983cd24fb0d6963f7d28e17f", "900150983cd24fb0d6963f7d28e17f7",
            "900150983cd24fb0d6963f7d28e17f7200", "900150983cd24fb0d6963f7d28e17f7g",
            " 00150983cd24fb0d6963f7d28e17f72" })
    void malformedHexIsRejected(final String hex) {
        assertThrows(IllegalArgumentException.class, () -> new Digest(DigestAlgorithm.MD5, hex));
    }

    @Test
    void rawBytesMustHaveTheAlgorithmsLength() {
        final var value = HexFormat.of().parseHex(MD5_HEX);
        assertEquals(new Digest(DigestAlgorithm.MD5, MD5_HEX), Digest.ofBytes(DigestAlgorithm.MD5, value));
        final var failure =
                assertThrows(IllegalArgumentException.class, () -> Digest.ofBytes(DigestAlgorithm.SHA1, value));
        assertEquals("A sha1 digest has 20 bytes, not 16", failure.getMessage());
    }

    @Test
    void sriKeepsOnlyTheStrongestAlgorithm() {
        assertEquals(Set.of(SHA256), Digest.parseSri(SHA1_SRI + " " + SHA256_SRI));
        assertEquals(Set.of(SHA256), Digest.parseSri(SHA256_SRI + " " + SHA1_SRI));
        assertEquals(Set.of(SHA1), Digest.parseSri(SHA1_SRI));
    }

    @Test
    void sriKeepsEveryValueOfTheStrongestAlgorithm() {
        final var zeros = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
        assertEquals(Set.of(SHA256, zeros), Digest
                .parseSri("\t" + SHA256_SRI + "?ct=text/css?x-y \n sha256-" + "A".repeat(43) + "= " + SHA256_SRI));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "sha3-!!", "-" + SHA256_SRI, "?" + SHA256_SRI, "blake2b-AAAA?opt" })
    void sriWithoutKnownAlgorithmIsEmpty(final String integrity) {
        assertEquals(Set.of(), Digest.parseSri(integrity));
    }

    @ParameterizedTest
    @ValueSource(strings = { "sha256-!!", "sha256-AAAA", "sha256", "sha1-!! " + SHA256_SRI })
    void malformedSriValueIsRejected(final String integrity) {
        assertThrows(IllegalArgumentException.class, () -> Digest.parseSri(integrity));
    }
}
