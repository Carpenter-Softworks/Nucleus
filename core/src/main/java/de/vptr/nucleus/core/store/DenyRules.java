package de.vptr.nucleus.core.store;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import de.vptr.nucleus.core.digest.Digest;

/**
 * What the store does not let out (ADR-24).
 *
 * @param digests
 *            content that no repository serves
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
        final var denied = this.paths.getOrDefault(key.repository(), Set.of());
        final var path = key.path();
        // The path's own starts, so that the cost does not grow with the number of rules.
        final var rule =
                IntStream.rangeClosed(0, path.length()).filter(end -> end == path.length() || path.charAt(end) == '/')
                        .mapToObj(end -> path.substring(0, end)).filter(denied::contains).findFirst();
        if (rule.isPresent()) {
            throw new DeniedException(rule.get());
        }
    }

    /** Refuses content that has one of these digests. */
    void check(final Set<Digest> content) throws DeniedException {
        final var rule = content.stream().filter(this.digests::contains).findFirst();
        if (rule.isPresent()) {
            throw new DeniedException(rule.get().toString());
        }
    }
}
