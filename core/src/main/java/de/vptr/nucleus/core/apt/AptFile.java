package de.vptr.nucleus.core.apt;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.http.RequestPath;

/**
 * What a request to an apt repository asks for: a package, the {@code InRelease} of a suite, or an index, by its hash
 * or by its name.
 *
 * <p>
 * A path with a final slash asks for nothing, and so does one with a segment that ends in {@code .diff}: a client that
 * used index patches would never ask for a whole index. A file that ends in {@code .deb} is a package, or nothing if
 * its name is longer than 255 characters or gives no package name. A path that ends in
 * {@code by-hash/SHA256/<64 hex digits>} or {@code by-hash/SHA512/<128>}, in lower case, is an index by its hash, and
 * any other with {@code by-hash} as its last segment but two is nothing.
 *
 * <p>
 * A suite is a directory {@code <base>dists/<suite>/}, the base being everything before the first segment
 * {@code dists}. Its {@code InRelease} lies directly in it, and every other file below it is an index by its name. A
 * path without a segment {@code dists} belongs to a flat repository, where each directory is a suite of its own. A
 * {@code Packages} in a compression other than {@code gz} or {@code xz} is nothing, so that a client takes one that
 * nucleus reads. Any other path asks for none of these.
 */
public sealed interface AptFile permits AptFile.Deb, AptFile.HashedIndex, AptFile.Release, AptFile.NamedIndex {

    /**
     * Empty for a path outside the grammar.
     *
     * @param below
     *            the path below the repository, without a leading slash, in canonical form
     */
    static Optional<AptFile> of(final String below) {
        final var slash = below.lastIndexOf('/') + 1;
        final var directory = below.substring(0, slash);
        final var file = below.substring(slash);
        // An empty file name is a final slash, or the empty path.
        if (file.isEmpty() || ("/" + below + "/").contains(".diff/")) {
            return Optional.empty();
        }
        if (file.endsWith(Deb.ENDING)) {
            return Deb.of(below, file).map(AptFile.class::cast);
        }
        final var byHash = HashedIndex.BY_HASH.matcher(below);
        if (byHash.find()) {
            return HashedIndex.of(below.substring(0, byHash.start()), byHash.group(1)).map(AptFile.class::cast);
        }
        return index(below, directory, file);
    }

    /** A file of a suite: its {@code InRelease}, or an index by its name. */
    private static Optional<AptFile> index(final String below, final String directory, final String file) {
        final var dists = Release.dists(directory);
        // Where the directory of the suite ends, which in a flat repository is the file's own.
        final var suite = dists < 0 ? directory.length() : directory.indexOf('/', dists + Release.DISTS.length()) + 1;
        if (dists < 0 ? "dists".equals(file) : suite == 0) {
            return Optional.empty();
        }
        final var release = new Release(below.substring(0, suite));
        final var name = below.substring(suite);
        if (Release.FILE.equals(name)) {
            return Optional.of(release);
        }
        return NamedIndex.isUnread(file) ? Optional.empty() : Optional.of(new NamedIndex(release, name));
    }

    /**
     * The package that a {@code Filename} of an index names, empty if it names none that a request could ask for.
     *
     * @param root
     *            what the index's {@code Filename} is relative to, as {@link HashedIndex#root()} gives it
     * @param filename
     *            as the index has it
     */
    static Optional<Deb> listed(final String root, final String filename) {
        var start = 0;
        while (filename.startsWith("./", start)) {
            start += 2;
        }
        final var path = root + filename.substring(start);
        // A path with an escape never comes back unchanged: it is decoded or refused.
        return RequestPath.canonical("/" + path).filter(("/" + path)::equals).flatMap(unchanged -> of(path))
                .filter(Deb.class::isInstance).map(Deb.class::cast);
    }

    /** The canonical path, for cache keys and deny rules. */
    String path();

    /** The path at the upstream, which is the request path. */
    default String upstreamPath() {
        return this.path();
    }

    /**
     * A package.
     *
     * @param name
     *            of the package, as the file name gives it
     * @param version
     *            as the file name gives it, empty if it gives none
     * @param upstreamPath
     *            the request path
     */
    record Deb(String name, Optional<String> version, String upstreamPath) implements AptFile {

        private static final String ENDING = ".deb";
        private static final int MAX_LENGTH = 255;
        /** Where a file name without {@code _} is split: at a hyphen before a digit. */
        private static final Pattern VERSION_HYPHEN = Pattern.compile("-(?=[0-9])");
        /** What would not be a segment of a canonical path. */
        private static final List<String> NO_SEGMENTS = List.of(".", "..");

        /**
         * The name and the version lead, and the request path follows a segment {@code -}, so that one deny rule covers
         * a package in every directory.
         */
        @Override
        public String path() {
            return this.name + this.version.map(text -> "/" + text).orElse("") + "/-/" + this.upstreamPath;
        }

        /** The cache key of a package without a digest on record. */
        public String unverifiedPath() {
            return this.path() + "/unverified";
        }

        private static Optional<Deb> of(final String path, final String file) {
            final var stem = file.substring(0, file.length() - ENDING.length());
            final var parts = stem.indexOf('_') < 0 ? VERSION_HYPHEN.split(stem, 2) : stem.split("_", 3);
            final var name = parts[0];
            final var version = parts.length > 1 ? parts[1] : "";
            return file.length() > MAX_LENGTH || name.isEmpty() || NO_SEGMENTS.contains(name)
                    || NO_SEGMENTS.contains(version) ? Optional.empty()
                            : Optional.of(new Deb(name, Optional.of(version).filter(text -> !text.isEmpty()), path));
        }
    }

    /**
     * An index by its hash, whose content never changes.
     *
     * @param directory
     *            the one that holds {@code by-hash}: empty, or ending in a slash
     * @param digest
     *            SHA-256 or SHA-512
     */
    record HashedIndex(String directory, Digest digest) implements AptFile {

        private static final Pattern BY_HASH = Pattern.compile("(?<![^/])by-hash/([^/]++/[^/]++)\\z");
        private static final Pattern DIGEST = Pattern.compile("SHA256/[0-9a-f]{64}|SHA512/[0-9a-f]{128}");

        /** Refuses a digest of another algorithm, for which there is no such path. */
        public HashedIndex {
            if (digest.algorithm() != DigestAlgorithm.SHA256 && digest.algorithm() != DigestAlgorithm.SHA512) {
                throw new IllegalArgumentException("Not the hash of an apt index");
            }
        }

        @Override
        public String path() {
            return this.directory + "by-hash/" + this.digest.algorithm().name() + "/" + this.digest.hex();
        }

        /**
         * What a {@code Filename} of the index is relative to, empty or ending in a slash: the base of a directory
         * below {@code dists}, else the directory itself.
         */
        public String root() {
            final var dists = Release.dists(this.directory);
            return dists < 0 ? this.directory : this.directory.substring(0, dists);
        }

        /** Whether this may be a {@code Packages}, since the path does not say which index it is. */
        public boolean mayListPackages() {
            final var above = this.directory.substring(0, Math.max(0, this.directory.length() - 1));
            return above.startsWith("binary-", above.lastIndexOf('/') + 1) || Release.dists(this.directory) < 0;
        }

        /** Of the two segments after {@code by-hash}, whose algorithm names are equally long. */
        private static Optional<HashedIndex> of(final String directory, final String hash) {
            return DIGEST.matcher(hash).matches() ? Optional.of(
                    new HashedIndex(directory, new Digest(DigestAlgorithm.valueOf(hash.substring(0, "SHA256".length())),
                            hash.substring("SHA256/".length()))))
                    : Optional.empty();
        }
    }

    /**
     * The {@code InRelease} of a suite, which names its indexes with their checksums.
     *
     * @param directory
     *            of the suite: empty, or ending in a slash
     */
    record Release(String directory) implements AptFile {

        private static final String FILE = "InRelease";
        private static final String DISTS = "dists/";

        @Override
        public String path() {
            return this.directory + FILE;
        }

        /** Where the first segment {@code dists} of a directory begins, negative if there is none. */
        private static int dists(final String directory) {
            return ("/" + directory).indexOf("/" + DISTS);
        }
    }

    /**
     * An index by its name, whose content changes with the {@code InRelease} that lists it.
     *
     * @param release
     *            the one that lists it
     * @param name
     *            below the directory of the release, as the release lists it
     */
    record NamedIndex(Release release, String name) implements AptFile {

        private static final String PACKAGES = "Packages";
        private static final List<String> READ = List.of(PACKAGES, PACKAGES + ".gz", PACKAGES + ".xz");

        /** The request path. It is no cache key: an index is cached by its hash. */
        @Override
        public String path() {
            return this.release.directory() + this.name;
        }

        /** Whether this is a {@code Packages}. */
        public boolean listsPackages() {
            return READ.contains(this.path().substring(this.directory().length()));
        }

        /** The same content by its hash, in the file's own directory. */
        public HashedIndex hashed(final Digest digest) {
            return new HashedIndex(this.directory(), digest);
        }

        private String directory() {
            return this.path().substring(0, this.path().lastIndexOf('/') + 1);
        }

        /** Whether the file is a {@code Packages} in a compression that nucleus does not read. */
        private static boolean isUnread(final String file) {
            return file.startsWith(PACKAGES + ".") && !READ.contains(file);
        }
    }
}
