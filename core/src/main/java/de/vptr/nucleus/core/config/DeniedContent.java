package de.vptr.nucleus.core.config;

import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.http.RequestPath;

/**
 * Reads the lists of what is not served. Common mistakes are refused, since a rule that matches nothing gives no sign.
 */
final class DeniedContent {

    private static final Pattern SHA256 = Pattern.compile("sha256:([0-9a-fA-F]{64})");
    /**
     * What a canonical path may hold and a rule may not: a wildcard, a version after an at sign or equals signs, or a
     * colon as in a URL, coordinates or a tag, but not in the path of a digest.
     */
    private static final Pattern NOT_IN_A_RULE = Pattern.compile("\\*|[^/]@|==|(?<!/sha(256|512)):");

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

    /** The paths in a repository of this format, each without a trailing slash. */
    static Set<String> paths(final Optional<YamlNode> list, final Format format) {
        return read(list, node -> {
            final var path = node.text().replaceFirst("/\\z", "");
            final var rooted = "/" + path + "/";
            if (RequestPath.canonical(rooted).filter(rooted::equals).isEmpty() || NOT_IN_A_RULE.matcher(path).find()) {
                throw node.error("must be a path within the repository, such as " + DeniedPathForms.example(format)
                        + ", without a leading slash, an empty or a dot segment, == or an @ within a segment, or a "
                        + "colon other than after /sha256 or /sha512, and of ASCII letters, digits and "
                        + "!$&'()+,-./:=@_~ only; a digest alone belongs in deniedDigests");
            }
            DeniedPathForms.check(node, path, format);
            return path;
        });
    }

    private static <T> Set<T> read(final Optional<YamlNode> list, final Function<YamlNode, T> entry) {
        return list.map(node -> node.list().stream().map(entry).collect(Collectors.toSet())).orElse(Set.of());
    }
}
