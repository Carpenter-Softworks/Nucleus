package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

class DenyRulesTest {

    static final Digest DENIED = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
    static final Digest OTHER = new Digest(DigestAlgorithm.SHA256, "11".repeat(32));
    private static final DenyRules RULES = new DenyRules(Set.of(DENIED), Map.of("releases", Set.of("a/b")));

    private static ResourceKey key(final String repository, final String path) {
        return new ResourceKey(repository, "https://upstream.example", path);
    }

    @ParameterizedTest
    @ValueSource(strings = { "a/b", "a/b/", "a/b/c.jar", "a/b/c/d" })
    void pathRuleCoversThePathAndAllBelowIt(final String path) {
        final var failure = assertThrows(DeniedException.class, () -> RULES.check(key("releases", path)));
        assertEquals("a/b", failure.rule());
        assertEquals("A deny rule names a/b", failure.getMessage());
        assertEquals(Optional.of("a/b"), RULES.ruleFor("releases", path));
    }

    @ParameterizedTest
    @ValueSource(strings = { "a", "a/", "a/bc", "a/b.jar", "a/B", "c/a/b" })
    void pathRuleCoversWholeSegmentsFromTheStartInTheirCase(final String path) {
        assertDoesNotThrow(() -> RULES.check(key("releases", path)));
        assertEquals(Optional.empty(), RULES.ruleFor("releases", path));
    }

    @Test
    void pathRuleCoversOnlyItsRepository() {
        assertDoesNotThrow(() -> RULES.check(key("snapshots", "a/b")));
        assertEquals(Optional.empty(), RULES.ruleFor("snapshots", "a/b"));
    }

    @Test
    void digestRuleCoversTheDigestAmongOthers() {
        final var failure = assertThrows(DeniedException.class, () -> RULES.check(Set.of(OTHER, DENIED)));
        assertEquals(DENIED.toString(), failure.rule());
        assertDoesNotThrow(() -> RULES.check(Set.of(OTHER)));
        assertDoesNotThrow(() -> RULES.check(Set.of()));
        assertEquals("A deny rule names " + DENIED, failure.getMessage());
        assertEquals(Optional.of(DENIED.toString()), RULES.ruleFor(Set.of(OTHER, DENIED)));
        assertEquals(Optional.empty(), RULES.ruleFor(Set.of(OTHER)));
        assertEquals(Optional.empty(), RULES.ruleFor(Set.of()));
    }

    @Test
    void laterChangesToTheCollectionsDoNotCount() {
        final var digests = new HashSet<Digest>();
        final var paths = new HashSet<String>();
        final var repositories = new HashMap<String, Set<String>>(Map.of("releases", paths));
        final var rules = new DenyRules(digests, repositories);
        digests.add(DENIED);
        paths.add("a");
        repositories.put("snapshots", Set.of("a"));
        assertDoesNotThrow(() -> rules.check(Set.of(DENIED)));
        assertDoesNotThrow(() -> rules.check(key("releases", "a")));
        assertDoesNotThrow(() -> rules.check(key("snapshots", "a")));
    }
}
