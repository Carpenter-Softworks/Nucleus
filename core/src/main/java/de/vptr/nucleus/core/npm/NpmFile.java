package de.vptr.nucleus.core.npm;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * What a request to an npm repository asks for: the document of a package, or the tarball of one version.
 *
 * <p>
 * A name is a part, or {@code @part/part}; a part is letters, digits, {@code .}, {@code _} and {@code -}, and begins
 * with neither {@code .} nor {@code _}. A version is three numbers separated by dots, then an optional pre-release
 * after {@code -} and optional build metadata after {@code +}. A tarball's path is
 * {@code <name>/-/<unscoped>-<version>.tgz}, where {@code unscoped} is the last part of the name. Any other path asks
 * for neither.
 */
public sealed interface NpmFile permits NpmFile.Metadata, NpmFile.Tarball {

    /**
     * Empty for a path that is neither a package's name nor a tarball's path.
     *
     * @param path
     *            below the repository, without a leading slash, in canonical form
     * @param accept
     *            all values of the request's {@code Accept} header joined by commas, empty if there is none. A package
     *            document is the abbreviated one if and only if this names its type, whatever the {@code q}
     */
    static Optional<NpmFile> of(final String path, final String accept) {
        // A file name holds no slash, so the last separator is the one.
        final var separator = path.lastIndexOf("/-/");
        final var name = separator < 0 ? path : path.substring(0, separator);
        if (!Metadata.NAME.matcher(name).matches()) {
            return Optional.empty();
        }
        if (separator < 0) {
            return Optional.of(new Metadata(name, accept.toLowerCase(Locale.ROOT).contains(Metadata.ABBREVIATED_TYPE)));
        }
        final var file = path.substring(separator + 3);
        final var prefix = Tarball.unscoped(name) + "-";
        return file.startsWith(prefix) && file.endsWith(".tgz")
                ? Tarball.of(name, file.substring(prefix.length(), file.length() - 4)).map(NpmFile.class::cast)
                : Optional.empty();
    }

    /**
     * The canonical path for cache keys: {@code <name>/-/full}, {@code <name>/-/abbreviated}, {@code <name>/<version>}.
     */
    String path();

    /**
     * The document of a package, which lists its versions.
     *
     * @param abbreviated
     *            whether it is the shorter representation that a client asks for to install
     */
    record Metadata(String name, boolean abbreviated) implements NpmFile {

        // What is optional is an empty alternative: SpotBugs takes a quantifier after a group that holds one for a
        // ReDoS. DeniedPathForms has a copy.
        private static final Pattern NAME =
                Pattern.compile("(?:@[A-Za-z0-9-][A-Za-z0-9._-]*+/|)[A-Za-z0-9-][A-Za-z0-9._-]*+");
        private static final String ABBREVIATED_TYPE = "application/vnd.npm.install-v1+json";

        /** Refuses a name outside the grammar. */
        public Metadata {
            if (!NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Not the name of an npm package");
            }
        }

        @Override
        public String path() {
            return this.name + (this.abbreviated ? "/-/abbreviated" : "/-/full");
        }

        /** The path at a registry: the name, with the slash of a scope escaped, as npm sends it. */
        public String upstreamPath() {
            return this.name.replace("/", "%2f");
        }

        /** The {@code Accept} to send upstream, whatever the client sent; npm's own for the abbreviated document. */
        public String accept() {
            return this.abbreviated ? ABBREVIATED_TYPE + "; q=1.0, application/json; q=0.8, */*" : "application/json";
        }
    }

    /** The tarball of one version of a package. */
    record Tarball(String name, String version) implements NpmFile {

        // DeniedPathForms has a copy.
        private static final Pattern VERSION =
                Pattern.compile("[0-9]++\\.[0-9]++\\.[0-9]++(?:-[0-9A-Za-z.-]++|)(?:\\+[0-9A-Za-z.-]++|)");

        /** Refuses a name or a version outside the grammar. */
        public Tarball {
            if (!Metadata.NAME.matcher(name).matches() || !VERSION.matcher(version).matches()) {
                throw new IllegalArgumentException("Not a version of an npm package");
            }
        }

        /**
         * Empty for a version outside the grammar.
         *
         * @param name
         *            of a package, within the grammar
         */
        public static Optional<Tarball> of(final String name, final String version) {
            return VERSION.matcher(version).matches() ? Optional.of(new Tarball(name, version)) : Optional.empty();
        }

        @Override
        public String path() {
            return this.name + "/" + this.version;
        }

        /** The path at a registry of the document of this one version, not of the tarball. */
        public String upstreamPath() {
            return this.listing().upstreamPath() + "/" + this.version;
        }

        /**
         * Where a client gets this tarball from nucleus.
         *
         * @param publicUrl
         *            of the repository, ending in a slash
         */
        public String link(final URI publicUrl) {
            return publicUrl + this.name + "/-/" + unscoped(this.name) + "-" + this.version + ".tgz";
        }

        /** The abbreviated document of the package, which lists this version too. */
        public Metadata listing() {
            return new Metadata(this.name, true);
        }

        private static String unscoped(final String name) {
            return name.substring(name.indexOf('/') + 1);
        }
    }
}
