package de.vptr.nucleus.core.apt;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;

class SuiteReleaseTest {

    private static final String MESSAGE = "-----BEGIN PGP SIGNED MESSAGE-----\n";
    private static final String SIGNATURE = "-----BEGIN PGP SIGNATURE-----\n";
    private static final String END = "-----END PGP SIGNATURE-----\n";
    private static final String NAME = "main/binary-amd64/Packages";
    private static final String HEX = "0f".repeat(32);
    private static final String ENTRY = " " + HEX + " 42 " + NAME + "\n";
    private static final String SECTION = "SHA256:\n" + ENTRY;
    private static final String SIGNED = MESSAGE + "Hash: SHA512\n\nOrigin: Test\n" + SECTION;
    private static final String DOCUMENT = SIGNED + SIGNATURE + "\nabcd\n" + END;
    private static final String HEX512 = "0e".repeat(64);
    private static final String SECTION512 = "SHA512:\n " + HEX512 + " 43 " + NAME + "\n";
    private static final String FORGED = "SHA256:\n " + "1".repeat(64) + " 1 " + NAME + "\n";

    private static Optional<SuiteRelease.Listed> find(final String document, final String name) throws IOException {
        return SuiteRelease.find(new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8)), name);
    }

    private static Optional<SuiteRelease.Listed> listed(final long size) {
        return Optional.of(new SuiteRelease.Listed(new Digest(DigestAlgorithm.SHA256, HEX), size));
    }

    private static Stream<String> documents() {
        return Stream.of(DOCUMENT, DOCUMENT + "\n \n", DOCUMENT.replace("\n", "\r\n"), DOCUMENT.stripTrailing(),
                DOCUMENT.replace("SHA256:", "sha256:"), DOCUMENT.replace("Hash: SHA512\n", ""));
    }

    @ParameterizedTest
    @MethodSource("documents")
    void readsClearsignedDocuments(final String document) throws IOException {
        assertDoesNotThrow(() -> SuiteRelease.check(document.getBytes(StandardCharsets.UTF_8)));
        assertEquals(listed(42), find(document, NAME));
    }

    private static Stream<String> noDocuments() {
        return Stream.of("", "<html>SHA256:</html>", SECTION, "\n" + DOCUMENT, "x\n" + DOCUMENT, SIGNED,
                SIGNED + SIGNATURE, SIGNED + END, DOCUMENT + "x\n", DOCUMENT + SIGNATURE + END,
                DOCUMENT.replace("\n\n", "\n"), MESSAGE + SIGNATURE + END, MESSAGE + "\n" + SIGNATURE + END,
                DOCUMENT.replace("SHA256:", "SHA384:"), DOCUMENT.replace("SHA256:", " SHA256:"),
                DOCUMENT.replace("SHA256:", " SHA512:"), MESSAGE + "\nOrigin: Test\n" + SIGNATURE + SECTION + END,
                MESSAGE + SECTION + "\nOrigin: Test\n" + SIGNATURE + END);
    }

    @ParameterizedTest
    @MethodSource("noDocuments")
    void refusesOtherDocuments(final String document) {
        final var refused = assertThrows(RefusedContentException.class,
                () -> SuiteRelease.check(document.getBytes(StandardCharsets.UTF_8)));

        assertEquals("Not a clearsigned InRelease with SHA256 or SHA512 checksums", refused.getMessage());
    }

    private static Stream<String> forgeries() {
        return Stream.of(FORGED + DOCUMENT, DOCUMENT + FORGED, SIGNED + SIGNATURE + "\n" + FORGED + END,
                MESSAGE + FORGED + "\n" + SECTION + SIGNATURE + END);
    }

    @ParameterizedTest
    @MethodSource("forgeries")
    void countsNothingOutsideTheSignedPart(final String document) throws IOException {
        final var found = find(document, NAME);

        assertEquals(document.startsWith(MESSAGE) ? listed(42) : Optional.empty(), found);
    }

    @Test
    void takesTheFirstReadableEntry() throws IOException {
        final var unreadable = " " + "1".repeat(63) + " 1 " + NAME + "\n " + "z".repeat(64) + " 1 " + NAME + "\n " + HEX
                + " -1 " + NAME + "\n " + HEX + " " + "1".repeat(19) + " " + NAME + "\n " + HEX + " 1 " + NAME + " x\n "
                + HEX + " 1\n";
        final var document = MESSAGE + "\nSHA256:\n" + unreadable + "\t" + HEX.toUpperCase(Locale.ROOT) + "\t7\t" + NAME
                + "\n " + "1".repeat(64) + " 9 " + NAME + "\n" + SIGNATURE + END;

        assertEquals(listed(7), find(document, NAME));
    }

    @Test
    void readsOnlyTheSha256Section() throws IOException {
        final var other = " " + "1".repeat(64) + " 1 " + NAME + "\n";
        final var document = MESSAGE + "\n" + other + "MD5Sum:\n" + other + SECTION + "SHA512:\n"
                + other.replace(NAME, "other") + SIGNATURE + END;

        assertEquals(listed(42), find(document, NAME));
        assertEquals(Optional.empty(), find(document, "other"));
    }

    /** A field outside the signed part does not count either. */
    @ParameterizedTest
    @ValueSource(strings = { "SHA512:", "sha512:" })
    void readsSha512WhereThereIsNoSha256(final String field) throws IOException {
        final var document =
                DOCUMENT.replace("Hash: SHA512\n", FORGED).replace(SECTION, SECTION512.replace("SHA512:", field));

        assertDoesNotThrow(() -> SuiteRelease.check(document.getBytes(StandardCharsets.UTF_8)));
        assertEquals(Optional.of(new SuiteRelease.Listed(new Digest(DigestAlgorithm.SHA512, HEX512), 43)),
                find(document, NAME));
    }

    /** Whichever comes first, and also for a name that only SHA-512 is given for. */
    @Test
    void prefersSha256ToSha512() throws IOException {
        final var more = SECTION512 + " " + HEX512 + " 44 other\n";
        for (final var sections : List.of(SECTION + more, more + SECTION)) {
            final var document = DOCUMENT.replace(SECTION, sections);

            assertEquals(listed(42), find(document, NAME));
            assertEquals(Optional.empty(), find(document, "other"));
        }
        assertEquals(Optional.empty(), find(DOCUMENT.replace(SECTION, "SHA256:\n" + SECTION512), NAME));
    }

    @Test
    void readsNoDigestOfAnotherLengthThanItsSection() throws IOException {
        final var longer = " " + HEX512 + " 1 " + NAME + "\n";

        assertEquals(listed(42), find(DOCUMENT.replace(SECTION, "SHA256:\n" + longer + ENTRY), NAME));
        assertEquals(Optional.empty(), find(DOCUMENT.replace(SECTION, "SHA512:\n" + ENTRY), NAME));
    }

    /** A carriage return alone ends no line for apt. */
    @Test
    void splitsAtLineFeedsOnly() throws IOException {
        assertEquals(Optional.empty(), find(MESSAGE + "\nOrigin: x\rSHA256:\n" + ENTRY + SIGNATURE + END, NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = { "Packages", "binary-amd64/Packages", "main/binary-amd64/Packages.gz",
            "MAIN/binary-amd64/Packages", "" })
    void findsExactNamesOnly(final String name) throws IOException {
        assertEquals(Optional.empty(), find(DOCUMENT, name));
    }
}
