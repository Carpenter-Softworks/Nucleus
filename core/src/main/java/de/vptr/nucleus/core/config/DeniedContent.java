package de.vptr.nucleus.core.config;

import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/**
 * Reads the lists of what is not served. Common mistakes are refused, since a rule that matches nothing gives no sign.
 */
final class DeniedContent {

    private static final Pattern SHA256 = Pattern.compile("sha256:([0-9a-fA-F]{64})");
    /**
     * An empty segment or a dot segment, a wildcard, a comment or an encoded character, a space, which two entries on
     * one line leave too, anything invisible, a version after an at sign or equals signs, or a colon as in a URL,
     * coordinates or a tag, but not in the path of a digest.
     */
    private static final Pattern NOT_A_PATH =
            Pattern.compile("(^|/)\\.{0,2}(/|\\z)|[*?#%\\\\\\p{Z}\\p{C}]|[^/]@|==|(?<!/sha(256|512)):");

    /** What the name of a PyPI project does not hold once {@code PypiFile} has normalised it. */
    private static final Pattern NOT_NORMALISED = Pattern.compile("[^a-z0-9-]|--|^-|-\\z");
    /**
     * What a PyPI rule may have after the project's name: the {@code -} of the pages, or a name that ends, in any case,
     * as one of these archives or installers does. A version does not, nor do most parts of a name.
     */
    private static final Pattern FILE_OR_PAGES =
            Pattern.compile("-|.*\\.(whl|egg|zip|tar|gz|tgz|bz2|tbz|xz|txz|z|lz|tlz|lzma|exe|msi|rpm|deb|dmg)",
                    Pattern.CASE_INSENSITIVE);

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
            if (NOT_A_PATH.matcher(path).find()) {
                throw node.error("must be a path within the repository, such as org/example/lib/1.4.2, without a "
                        + "leading slash, an empty or a dot segment, a space or an invisible character, any of "
                        + "*?#%\\, == or an @ within a segment, or a colon other than after /sha256 or /sha512; a "
                        + "digest alone belongs in deniedDigests");
            }
            if (format == Format.PYPI) {
                requireProjectOrFile(node, path.split("/"));
            }
            return path;
        });
    }

    private static void requireProjectOrFile(final YamlNode node, final String... segments) {
        if (NOT_NORMALISED.matcher(segments[0]).find()) {
            throw node.error("must start with the project's name in lower case, with a single - in place of each "
                    + "run of -, _ and ., such as zope-interface");
        }
        if (segments.length > 1 && !FILE_OR_PAGES.matcher(segments[1]).matches()) {
            throw node.error("must have the name of an archive or an installer after the project's, such as "
                    + "zope-interface/zope_interface-8.7.tar.gz; a version or a part of a name covers no file, so "
                    + "deny each file of a version, or the project");
        }
    }

    private static <T> Set<T> read(final Optional<YamlNode> list, final Function<YamlNode, T> entry) {
        return list.map(node -> node.list().stream().map(entry).collect(Collectors.toSet())).orElse(Set.of());
    }
}
