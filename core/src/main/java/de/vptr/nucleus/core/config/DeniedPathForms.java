package de.vptr.nucleus.core.config;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Refuses a deny rule that is known to cover nothing in its format, and warns about one that probably does not. It
 * knows common mistakes only: a rule that passes can still cover nothing.
 *
 * <p>
 * A rule is compared by whole segments with canonical paths, which only the format packages make, and this one cannot
 * import them, since they import it. So some patterns here are copies of a format's grammar; the others are guesses
 * about mistakes.
 */
final class DeniedPathForms {

    // Copies of NpmFile's grammar.
    private static final String NPM_PART = "[A-Za-z0-9-][A-Za-z0-9._-]*+";
    private static final String NPM_VERSION = "[0-9]++\\.[0-9]++\\.[0-9]++(?:-[0-9A-Za-z.-]++|)(?:\\+[0-9A-Za-z.-]++|)";
    /** A scope, or a package, its documents or one of its versions. */
    private static final Pattern NPM_RULE = Pattern.compile("@" + NPM_PART + "|(?:@" + NPM_PART + "/|)" + NPM_PART
            + "(?:/-(?:/full|/abbreviated|)|/" + NPM_VERSION + "|)");

    /** A copy of what NvdFile serves. */
    private static final Pattern NVD_FILE = Pattern.compile("nvdcve-2\\.0-(?:modified|20\\d\\d)\\.(?:meta|json\\.gz)");

    // Copies of OciFile's grammar. A name is checked by what is wrong in it: as one expression it would repeat a group
    // that holds a quantifier.
    private static final String OCI_DIGEST = "(?:sha256:[0-9a-f]{64}|sha512:[0-9a-f]{128})";
    private static final Pattern OCI_REFERENCE = Pattern.compile(
            "/(?:manifests/(?:[A-Za-z0-9_][A-Za-z0-9._-]{0,127}+|" + OCI_DIGEST + ")|blobs/" + OCI_DIGEST + ")\\z");
    private static final Pattern NOT_AN_IMAGE_NAME =
            Pattern.compile("[^a-z0-9._/-]|\\A[._/-]|[._/-]\\z|[./][._/-]|-[._/]|_[./-]|___");
    /**
     * A name that begins as a client's does, with {@code v2} or a registry's host, or has more after a kind of file
     * than a reference.
     */
    private static final Pattern DOUBTFUL_IMAGE = Pattern.compile("\\A(?:v2|[^/.]*+\\.[^/]*+)/|/(?:blobs|manifests)/");
    /** A tag as the last part of a name, as far as it can be told from one: {@code 7zip} is a name. */
    private static final Pattern TAG_IN_NAME = Pattern.compile("/(?:latest|v?+[0-9]++(?:[.-][^/]*+|))\\z");

    // The kinds and the version are P2File's.
    private static final String P2_KIND = "(?:plugins|features|binary)";
    private static final String P2_VERSION = "[0-9]++\\.[0-9]++\\.[0-9]++(?:\\.[A-Za-z0-9_-]++|)";
    /**
     * The file of a plugin or a feature, whose id and version the path has as two segments, or its ending left on them.
     */
    private static final Pattern P2_JAR = Pattern.compile("[_/]" + P2_VERSION + "\\.jar\\z");
    /**
     * A kind after a directory, although an artifact's path begins with it; an id followed by part of a version; an id
     * and a version joined as in a file name; or an id as p2 writes that of a feature.
     */
    private static final Pattern DOUBTFUL_P2 = Pattern.compile("/" + P2_KIND + "(?![^/])|\\A" + P2_KIND + "/[^/]++/(?!"
            + P2_VERSION + "(?![^/]))|_" + P2_VERSION + "\\z|\\.feature\\.(?:group|jar)(?![^/])");
    /**
     * What looks like an id, where a kind or a directory belongs: a dot before a letter. Not a document's name, nor
     * what begins with a digit, as a directory for {@code 7.74.1.Final} does.
     */
    private static final Pattern P2_ID_FIRST =
            Pattern.compile("\\A(?!(?:p2\\.index|(?:content|artifacts|compositeContent|compositeArtifacts)\\.jar)\\z)"
                    + "[A-Za-z][^/]*\\.[A-Za-z]");

    /** The path of a cached package: its name, its version if it has one, and {@code -}. */
    private static final Pattern APT_PACKAGE = Pattern.compile("\\A[^/]++/(?:[^/]++/|)-(?![^/])");
    /**
     * The directory where a Debian archive has its packages' files; or a name, a version and an architecture joined as
     * in a file name, since a name and a version hold no underscore.
     */
    private static final Pattern DOUBTFUL_APT = Pattern.compile("(?<![^/])pool(?![^/])|\\A(?:[^/]++/|)[^/_]*+_");

    /** What the name of a PyPI project does not hold once {@code PypiFile} has normalised it. */
    private static final Pattern NOT_NORMALISED = Pattern.compile("[^a-z0-9-]|--|^-|-\\z");
    /**
     * What a PyPI rule may have after the project's name: the {@code -} of the pages, or a name that ends, in any case,
     * as one of these archives or installers does. A version does not, nor do most parts of a name.
     */
    private static final Pattern FILE_OR_PAGES =
            Pattern.compile("-|.*\\.(whl|egg|zip|tar|gz|tgz|bz2|tbz|xz|txz|z|lz|tlz|lzma|exe|msi|rpm|deb|dmg)",
                    Pattern.CASE_INSENSITIVE);

    private DeniedPathForms() {
    }

    /** A right rule in this format, for messages. */
    static String example(final Format format) {
        return switch (format) {
            case APT -> "libfoo/1.2-1";
            case MAVEN -> "org/example/lib/1.4.2";
            case NPM -> "lib/1.4.2";
            case NVD -> "nvdcve-2.0-2024.json.gz";
            case OCI -> "library/debian/manifests/12.1";
            case P2 -> "plugins/org.example.core/1.2.0.v1";
            case PYPI -> "zope-interface/zope_interface-8.7.tar.gz";
        };
    }

    /**
     * Refuses the rule, or warns about it once, if it looks wrong.
     *
     * @param path
     *            the rule's canonical path, without a trailing slash
     */
    static void check(final YamlNode rule, final String path, final Format format) {
        // An expression, so that a new format does not compile without its check.
        final Optional<String> warning = switch (format) {
            case APT -> apt(rule, path);
            case MAVEN -> maven(path);
            case NPM -> npm(rule, path);
            case NVD -> nvd(rule, path);
            case OCI -> oci(rule, path);
            case P2 -> p2(rule, path);
            case PYPI -> pypi(rule, path.split("/"));
        };
        warning.ifPresent(rule::warn);
    }

    private static Optional<String> apt(final YamlNode rule, final String path) {
        if (APT_PACKAGE.matcher(path).find()) {
            return Optional.empty();
        }
        if (path.endsWith(".deb") || path.contains("=")) {
            throw rule.error("names a file as its URL does, or a version after =, which covers nothing; must be a "
                    + "package or one version of it as the file name has them, such as libfoo or libfoo/1.2-1");
        }
        return warningIf(DOUBTFUL_APT.matcher(path).find(), "covers nothing unless a package or a directory with "
                + "indexes has such a name: a package is libfoo, and one version of it libfoo/1.2-1, wherever its file "
                + "lies");
    }

    /** An upstream may have a directory with a dot in its name, which has no other spelling. */
    private static Optional<String> maven(final String path) {
        return warningIf(path.split("/", -1)[0].contains("."),
                "covers nothing unless the first directory has a dot in its "
                        + "name: write each part of the group as a directory, such as org/example/lib/1.4.2, and "
                        + "nothing of a URL before it");
    }

    private static Optional<String> npm(final YamlNode rule, final String path) {
        // A version may end in .tgz by the grammar, but such a rule is rather a tarball's name.
        if (!NPM_RULE.matcher(path).matches() || path.endsWith(".tgz")) {
            throw rule.error("must be a scope, a package or a full version of one, such as '@example', "
                    + "'@example/lib' or lib/1.4.2; the name or the link of a tarball covers nothing");
        }
        return Optional.empty();
    }

    private static Optional<String> nvd(final YamlNode rule, final String path) {
        if (!NVD_FILE.matcher(path).matches()) {
            throw rule.error("must be the name of a feed or of its .meta, with a year or modified, such as "
                    + "nvdcve-2.0-2024.json.gz");
        }
        return Optional.empty();
    }

    private static Optional<String> oci(final YamlNode rule, final String path) {
        final var name = OCI_REFERENCE.matcher(path).replaceFirst("");
        if (NOT_AN_IMAGE_NAME.matcher(name).find()) {
            throw rule.error("must be an image's name in lower case, such as example-org/example-image, alone or "
                    + "followed by /manifests/ and a tag, or by /manifests/ or /blobs/ and a full digest in lower "
                    + "case");
        }
        return warningIf(DOUBTFUL_IMAGE.matcher(name).find() || (name.equals(path) && TAG_IN_NAME.matcher(path).find()),
                "covers nothing unless names of images at the upstream are or begin so: otherwise leave out v2 and the "
                        + "registry's host, write library/ before an official image of Docker Hub, and a tag as in "
                        + "library/debian/manifests/12.1");
    }

    private static Optional<String> p2(final YamlNode rule, final String path) {
        if (P2_JAR.matcher(path).find()) {
            throw rule.error("ends in .jar as a file does, which covers nothing; must be plugins/<id>/<version>, or "
                    + "plugins/<id> for every version, and likewise with features or binary");
        }
        return warningIf(DOUBTFUL_P2.matcher(path).find() || P2_ID_FIRST.matcher(path).find(),
                "covers nothing unless an id or a directory really has such a name: an artifact is "
                        + "plugins/<id>/<version>, or plugins/<id> for every version, whichever directory it lies in, "
                        + "and likewise with features or binary; the id of a feature has no .feature.group");
    }

    private static Optional<String> pypi(final YamlNode rule, final String... segments) {
        if (NOT_NORMALISED.matcher(segments[0]).find()) {
            throw rule.error("must start with the project's name in lower case, with a single - in place of each "
                    + "run of -, _ and ., such as zope-interface");
        }
        if (segments.length > 1 && !FILE_OR_PAGES.matcher(segments[1]).matches()) {
            throw rule.error("must have the name of an archive or an installer after the project's, such as "
                    + "zope-interface/zope_interface-8.7.tar.gz; a version or a part of a name covers no file, so "
                    + "deny each file of a version, or the project");
        }
        return Optional.empty();
    }

    private static Optional<String> warningIf(final boolean doubtful, final String warning) {
        return doubtful ? Optional.of(warning) : Optional.empty();
    }
}
