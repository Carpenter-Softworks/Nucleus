package de.vptr.nucleus.core.config;

import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/** Reads the lists of what is not served. What could never match anything is refused, since nobody would notice. */
final class DeniedContent {

    private static final Pattern SHA256 = Pattern.compile("sha256:([0-9a-fA-F]{64})");
    /**
     * An empty segment or a dot segment, a wildcard, a control character, or the colon of a URL, a digest or a
     * package's coordinates.
     */
    private static final Pattern NOT_A_PATH = Pattern.compile("(^|/)\\.{0,2}(/|$)|\\*|\\p{Cc}|^[^/]*:");

    private DeniedContent() {
    }

    static Set<Digest> digests(final Optional<YamlNode> list) {
        return read(list, node -> {
            final var digest = SHA256.matcher(node.text());
            if (!digest.matches()) {
                throw node.error("must be sha256: and 64 hex digits");
            }
            return new Digest(DigestAlgorithm.SHA256, digest.group(1));
        });
    }

    /** The paths, each without a trailing slash. */
    static Set<String> paths(final Optional<YamlNode> list) {
        return read(list, node -> {
            final var path = node.text().replaceFirst("/\\z", "");
            if (NOT_A_PATH.matcher(path).find()) {
                throw node.error("must be a path within the repository, such as org/example/lib/1.4.2, without a "
                        + "wildcard, a leading slash, an empty or a dot segment, or a colon in its first segment");
            }
            return path;
        });
    }

    private static <T> Set<T> read(final Optional<YamlNode> list, final Function<YamlNode, T> entry) {
        return list.map(node -> node.list().stream().map(entry).collect(Collectors.toSet())).orElse(Set.of());
    }
}
