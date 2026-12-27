package de.vptr.nucleus.core.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import de.vptr.nucleus.core.digest.Digest;

class UiRulesTest {

    private static final String PROOF = "nucleus_ui_" + "ab".repeat(32);
    private static final String TOKEN = "nucleus_" + "ab".repeat(32);

    @Test
    void letsTheProofIn() {
        assertInstanceOf(UiPass.class, rules(PROOF).check(List.of(PROOF)));
    }

    @ParameterizedTest
    @MethodSource("notOne")
    void refusesNoneAndTwo(final List<String> headers) {
        assertRefused("no single proof header", rules(PROOF).check(headers));
    }

    static Stream<Named<List<String>>> notOne() {
        return Stream.of(Named.of("none", List.of()), Named.of("two", List.of(PROOF, PROOF)));
    }

    /** Each is refused although its own hash is the one in the file. */
    @ParameterizedTest
    @MethodSource("anotherForm")
    void refusesAnotherForm(final String value) {
        assertRefused("a proof of another form", rules(value).check(List.of(value)));
    }

    static Stream<Named<String>> anotherForm() {
        return Stream.of(Named.of("empty", ""), Named.of("a client's token", TOKEN),
                Named.of("in capitals", PROOF.toUpperCase(Locale.ROOT)), Named.of("too short", "nucleus_ui_ab"),
                Named.of("too long", PROOF + "0"), Named.of("with a newline", PROOF + "\n"),
                Named.of("after a space", " " + PROOF));
    }

    @Test
    void refusesAnUnknownProof() {
        assertRefused("an unknown proof", rules(PROOF).check(List.of("nucleus_ui_" + "cd".repeat(32))));
    }

    @Test
    void letsNobodyInWithoutConfiguredProof() {
        assertRefused("an unknown proof", new UiRules(Optional.empty()).check(List.of(PROOF)));
    }

    /** The reasons are compared as a whole, so none holds anything that was sent. */
    private static void assertRefused(final String reason, final UiAccess access) {
        assertEquals(new Refusal(403, Optional.of(reason)), access);
    }

    private static UiRules rules(final String known) {
        return new UiRules(Optional.of(Digest.sha256Of(known.getBytes(StandardCharsets.ISO_8859_1))));
    }
}
