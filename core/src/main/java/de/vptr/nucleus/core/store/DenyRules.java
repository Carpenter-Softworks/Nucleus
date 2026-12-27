package de.vptr.nucleus.core.store;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import de.vptr.nucleus.core.digest.Digest;

/**
 * What the store does not let out (ADR-24).
 *
 * @param digests
 *            content that no repository is to serve
 * @param paths
 *            what a repository, named by the key, does not serve: each path covers itself and everything below it by
 *            whole segments. A path has no leading or trailing slash
 */
public record DenyRules(Set<Digest> digests, Map<String, Set<String>> paths) {

    /** Copies the collections. */
    public DenyRules {
        digests = Set.copyOf(digests);
        // Map.copyOf, which SpotBugs knows to be a copy, around one that copies the sets too.
        paths = Map.copyOf(paths.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, entry -> Set.copyOf(entry.getValue()))));
    }

    /** Refuses a key whose path a rule of its repository covers. */
    void check(final ResourceKey key) throws DeniedException {
        final var rule = this.ruleFor(key.repository(), key.path());
        if (rule.isPresent()) {
            throw new DeniedException(rule.get());
        }
    }

    /** Refuses content that has one of these digests. */
    void check(final Set<Digest> content) throws DeniedException {
        final var rule = this.ruleFor(content);
        if (rule.isPresent()) {
            throw new DeniedException(rule.get());
        }
    }

    /** The path rule of this repository that covers the path, if one does. */
    Optional<String> ruleFor(final String repository, final String path) {
        final var covered = path + "/";
        return this.paths.getOrDefault(repository, Set.of()).stream().filter(denied -> covered.startsWith(denied + "/"))
                .findFirst();
    }

    /** The digest rule that names one of these digests, if one does, as {@code sha256:<hex>}. */
    Optional<String> ruleFor(final Set<Digest> content) {
        return content.stream().filter(this.digests::contains).findFirst().map(Digest::toString);
    }
}
