package de.vptr.nucleus.core.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDate;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.AccessToken;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.store.ResourceKey;

class AccessRulesTest {

    private static final String ADDRESS = "the-client-address";
    private static final LocalDate LAST_DAY = LocalDate.parse("2026-06-30");
    private static final Instant ON_LAST_DAY = Instant.parse("2026-06-30T23:59:59Z");
    private static final String TOKEN = token();
    private static final String UNLISTED = token();
    /** A password that somebody chose, whose hash is in the file although no token has this form. */
    private static final String CHOSEN = "correct horse battery staple";
    private static final String SHOUTED = token().toUpperCase(Locale.ROOT);
    /** The UI's proof, whose hash is in the file although no token has this form. */
    private static final String PROOF = "nucleus_ui_" + "ab".repeat(32);

    private static final List<AccessToken> TOKENS =
            List.of(accessToken("chosen", CHOSEN), accessToken("shouted", SHOUTED), accessToken("proof", PROOF),
                    accessToken("ci", TOKEN), accessToken("unlisted", UNLISTED));
    private static final Repository RESTRICTED = repository("restricted", "chosen", "shouted", "proof", "ci");

    @ParameterizedTest
    @ValueSource(strings = { "Basic", "basic", "BASIC " })
    void letsListedTokenIn(final String scheme) {
        final var grant = grant(check(RESTRICTED, scheme + " " + encoded("ci:" + TOKEN)));
        assertEquals("token ci", grant.client());
        assertTrue(grant.isRestricted());
        assertTrue(grant.covers(new ResourceKey("restricted", "upstream", "path")));
        assertFalse(grant.covers(new ResourceKey("releases", "upstream", "path")));
    }

    @Test
    void ignoresTheUserNameWhateverItsBytes() {
        final var login = "ÿ\0Ã¿:" + TOKEN;
        assertEquals("token ci", grant(check(RESTRICTED, "Basic " + encoded(login))).client());
        assertEquals("token ci", grant(check(RESTRICTED, "Basic " + encoded(":" + TOKEN))).client());
    }

    @Test
    void letsOneTokenIntoEveryRepositoryThatListsIt() {
        final var second = repository("second", "ci");
        assertEquals("token ci", grant(check(second, basic(TOKEN))).client());
        assertEquals("token ci", grant(check(RESTRICTED, basic(TOKEN))).client());
    }

    @ParameterizedTest
    @MethodSource("anyHeaders")
    void anonymousRepositoryLooksAtNoHeader(final List<String> authorization) {
        final var repository = repository("releases", Repository.ANONYMOUS);
        final var grant = grant(rules(ON_LAST_DAY).check(repository, authorization, ADDRESS));
        assertEquals(ADDRESS, grant.client());
        assertFalse(grant.isRestricted());
        assertTrue(grant.covers(new ResourceKey("releases", "upstream", "path")));
    }

    static Stream<Named<List<String>>> anyHeaders() {
        return Stream.of(Named.of("none", List.of()), Named.of("valid", List.of(basic(TOKEN))),
                Named.of("wrong", List.of(basic(token()))), Named.of("two", List.of("a", "b")));
    }

    @Test
    void asksForLoginWithoutReason() {
        assertEquals(new Refusal(401, Optional.empty()), rules(ON_LAST_DAY).check(RESTRICTED, List.of(), ADDRESS));
    }

    @ParameterizedTest
    @MethodSource("malformed")
    void refusesWhatIsNotOneBasicLogin(final List<String> authorization) {
        assertRefused(401, "the Authorization header is not one Basic login",
                rules(ON_LAST_DAY).check(RESTRICTED, authorization, ADDRESS));
    }

    static Stream<Named<List<String>>> malformed() {
        final var login = encoded("ci:" + TOKEN);
        return Stream.of(Named.of("two values", List.of(basic(TOKEN), basic(TOKEN))),
                Named.of("another scheme", List.of("Bearer " + login)), Named.of("no scheme", List.of(login)),
                Named.of("scheme alone", List.of("Basic")), Named.of("no space", List.of("Basic" + login)),
                Named.of("nothing after it", List.of("Basic ")), Named.of("empty", List.of("")),
                Named.of("not Base64", List.of("Basic !!!")),
                Named.of("text after the login", List.of("Basic " + login + " more")),
                Named.of("no colon", List.of("Basic " + encoded(TOKEN))));
    }

    /** Made to be read again and again by a pattern that backtracks: a dot does not match the last character. */
    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void readsHostileHeaderInLinearTime() {
        assertRefused(401, "the Authorization header is not one Basic login",
                check(RESTRICTED, "Basic" + " ".repeat(200_000) + "\u0085"));
    }

    @ParameterizedTest
    @MethodSource("unknownPasswords")
    void refusesAnUnknownPassword(final String password) {
        assertRefused(401, "unknown password", check(RESTRICTED, basic(password)));
    }

    static Stream<Named<String>> unknownPasswords() {
        return Stream.of(Named.of("another token", token()), Named.of("empty", ""),
                Named.of("chosen, its hash in the file", CHOSEN),
                Named.of("in capitals, its hash in the file", SHOUTED),
                Named.of("the UI's proof, its hash in the file", PROOF),
                Named.of("after a second colon", "more:" + TOKEN), Named.of("with a newline", TOKEN + "\n"),
                Named.of("too long", TOKEN + "0"));
    }

    @Test
    void refusesTokenAfterItsLastDayInUtc() {
        final var after = rules(ON_LAST_DAY.plusSeconds(1));
        assertRefused(401, "token ci has expired", after.check(RESTRICTED, List.of(basic(TOKEN)), ADDRESS));
        // Before the list: an expired token says so wherever it is used.
        assertRefused(401, "token unlisted has expired", after.check(RESTRICTED, List.of(basic(UNLISTED)), ADDRESS));
    }

    @Test
    void forbidsTokenThatIsNotListed() {
        assertRefused(403, "token unlisted is not listed in access", check(RESTRICTED, basic(UNLISTED)));
    }

    @ParameterizedTest
    @MethodSource("hostsThatLetIn")
    void letsIntoTheVersionCheckOfHost(final List<Repository> repositories, final List<String> authorization) {
        assertEquals(Optional.empty(), rules(ON_LAST_DAY).checkHost(repositories, authorization));
    }

    static Stream<Arguments> hostsThatLetIn() {
        final var open = repository("open", Repository.ANONYMOUS);
        final var other = repository("other", "unlisted");
        final List<String> none = List.of();
        return Stream.of(arguments(List.of(), none), arguments(List.of(open), none),
                arguments(List.of(open, open), List.of(basic(token()))), arguments(List.of(open), List.of("a", "b")),
                arguments(List.of(open, RESTRICTED), List.of(basic(TOKEN))),
                arguments(List.of(RESTRICTED), List.of(basic(TOKEN))),
                arguments(List.of(RESTRICTED, other), List.of(basic(TOKEN))),
                arguments(List.of(RESTRICTED, other), List.of(basic(UNLISTED))));
    }

    /** An open repository beside the restricted one changes nothing, though everyone may read it. */
    @ParameterizedTest
    @MethodSource("refusedLogins")
    void refusesTheVersionCheckOfHost(final List<String> authorization, final Instant now, final Refusal refusal) {
        final var open = repository("open", Repository.ANONYMOUS);
        for (final var repositories : List.of(List.of(RESTRICTED), List.of(open, RESTRICTED),
                List.of(RESTRICTED, open))) {
            assertEquals(Optional.of(refusal), rules(now).checkHost(repositories, authorization));
        }
    }

    static Stream<Arguments> refusedLogins() {
        return Stream.of(arguments(List.of(), ON_LAST_DAY, new Refusal(401, Optional.empty())),
                arguments(List.of("Basic"), ON_LAST_DAY,
                        new Refusal(401, Optional.of("the Authorization header is not one Basic login"))),
                arguments(List.of(basic(token())), ON_LAST_DAY, new Refusal(401, Optional.of("unknown password"))),
                arguments(List.of(basic(TOKEN)), ON_LAST_DAY.plusSeconds(1),
                        new Refusal(401, Optional.of("token ci has expired"))),
                arguments(List.of(basic(UNLISTED)), ON_LAST_DAY,
                        new Refusal(403, Optional.of("token unlisted is not listed in access"))));
    }

    /** The reasons are compared as a whole, so none holds anything that was sent. */
    private static void assertRefused(final int status, final String reason, final Access access) {
        assertEquals(new Refusal(status, Optional.of(reason)), access);
    }

    private static Grant grant(final Access access) {
        return assertInstanceOf(Grant.class, access);
    }

    private static Access check(final Repository repository, final String authorization) {
        return rules(ON_LAST_DAY).check(repository, List.of(authorization), ADDRESS);
    }

    private static AccessRules rules(final Instant now) {
        return new AccessRules(TOKENS, InstantSource.fixed(now));
    }

    private static Repository repository(final String name, final String... access) {
        return new Repository(name, Format.MAVEN, URI.create("https://nucleus.example.org/" + name + "/"),
                Set.of(access), List.of(), Optional.empty(), new Freshness(Duration.ZERO, Duration.ZERO, false),
                Set.of(), Optional.empty());
    }

    private static AccessToken accessToken(final String name, final String password) {
        return new AccessToken(name, Digest.sha256Of(password.getBytes(StandardCharsets.ISO_8859_1)), LAST_DAY);
    }

    private static String token() {
        final var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return "nucleus_" + HexFormat.of().formatHex(bytes);
    }

    private static String basic(final String password) {
        return "Basic " + encoded("ci:" + password);
    }

    private static String encoded(final String login) {
        return Base64.getEncoder().encodeToString(login.getBytes(StandardCharsets.ISO_8859_1));
    }
}
