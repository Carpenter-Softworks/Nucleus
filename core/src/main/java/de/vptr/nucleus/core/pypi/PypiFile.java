package de.vptr.nucleus.core.pypi;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * What a request to a PyPI repository asks for: the index page of a project, a distribution file, or the metadata file
 * of a distribution.
 *
 * <p>
 * A project is letters, digits, {@code .}, {@code _} and {@code -}, and begins and ends with a letter or a digit; its
 * page is {@code <project>} with or without a final slash. A file's path is {@code <project>/<filename>}, where a file
 * name is letters, digits, {@code .}, {@code _}, {@code +}, {@code !} and {@code -}, begins with a letter, a digit or
 * {@code _}, and does not end in {@code .metadata}. A file's path with {@code .metadata} after it asks for the file's
 * metadata. Any other path asks for none of them.
 *
 * <p>
 * A file has a second spelling for uv, which uses nucleus as a proxy index: {@code -/files/}, the file's path at the
 * original index, and {@code .metadata} after that for its metadata. The directories of that path are ignored. The
 * project comes from the file's name: what precedes the first {@code -} of a wheel or an egg, and of any other file
 * what precedes the last {@code -} that has a digit, or {@code v} and a digit, after it. A name that gives no project
 * asks for nothing.
 *
 * <p>
 * The records hold the normalised name of the project: every run of {@code .}, {@code _} and {@code -} is one
 * {@code -}, and letters are lower case. A file name is kept as it is.
 */
public sealed interface PypiFile permits PypiFile.Page, PypiFile.Distribution, PypiFile.Metadata {

    /** The type of the JSON page, which is the {@code Accept} to send upstream for a page, whatever the client sent. */
    String JSON_TYPE = "application/vnd.pypi.simple.v1+json";

    /**
     * Empty for a path that is neither a project's page, a file nor a file's metadata.
     *
     * @param path
     *            below the repository, without a leading slash, in canonical form
     * @param accept
     *            all values of the request's {@code Accept} header joined by commas, empty if there is none. A page is
     *            the JSON one if and only if this names {@link #JSON_TYPE}, whatever the {@code q}
     */
    static Optional<PypiFile> of(final String path, final String accept) {
        final var plain = Distribution.firstSpelling(path);
        final var separator = plain.indexOf('/');
        final var spelling = separator < 0 ? plain : plain.substring(0, separator);
        if (!Page.PROJECT.matcher(spelling).matches()) {
            return Optional.empty();
        }
        final var project = Page.normalised(spelling);
        final var file = separator < 0 ? "" : plain.substring(separator + 1);
        if (file.isEmpty()) {
            return Optional.of(new Page(project, Page.namesJson(accept)));
        }
        final var metadata = file.endsWith(Metadata.SUFFIX);
        final var filename = metadata ? file.substring(0, file.length() - Metadata.SUFFIX.length()) : file;
        if (!Distribution.isFilename(filename)) {
            return Optional.empty();
        }
        return Optional.of(metadata ? new Metadata(project, filename) : new Distribution(project, filename));
    }

    /** The normalised name of the project. */
    String project();

    /**
     * The canonical path for cache keys: {@code <project>/-/json}, {@code <project>/-/html},
     * {@code <project>/<filename>}, {@code <project>/<filename>/metadata}.
     */
    String path();

    /** The path of the project's page at an index, which is what nucleus asks for in every case. */
    default String upstreamPath() {
        return this.project() + "/";
    }

    /**
     * The index page of a project, which lists its files.
     *
     * @param json
     *            whether it is the JSON representation, else the HTML one
     */
    record Page(String project, boolean json) implements PypiFile {

        private static final Pattern PROJECT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*+(?<![._-])");
        private static final Pattern SEPARATORS = Pattern.compile("[._-]++");

        /** Refuses a project outside the grammar or not normalised. */
        public Page {
            if (!PROJECT.matcher(project).matches() || !normalised(project).equals(project)) {
                throw new IllegalArgumentException("Not the normalised name of a PyPI project");
            }
        }

        @Override
        public String path() {
            return this.project + (this.json ? "/-/json" : "/-/html");
        }

        /** The content type that nucleus sends this page with. */
        public String contentType() {
            return this.json ? JSON_TYPE : "text/html; charset=utf-8";
        }

        private static boolean namesJson(final String accept) {
            return accept.toLowerCase(Locale.ROOT).contains(JSON_TYPE);
        }

        private static String normalised(final String project) {
            return SEPARATORS.matcher(project).replaceAll("-").toLowerCase(Locale.ROOT);
        }
    }

    /** A distribution file of a project. */
    record Distribution(String project, String filename) implements PypiFile {

        private static final Pattern FILENAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._+!-]*+(?<!\\.metadata)");
        /** How the second spelling of a file begins. */
        private static final String PROXIED = "-/files/";
        /** A character that no segment of that spelling has, an empty segment, or one that starts with a dot. */
        private static final Pattern NOT_PROXIED = Pattern.compile("[^A-Za-z0-9._+!/-]|/[./]");
        private static final Pattern VERSION = Pattern.compile("-v?+[0-9]");

        /** Whether this is the name of a distribution file. */
        static boolean isFilename(final String name) {
            return FILENAME.matcher(name).matches();
        }

        /**
         * The path with the first spelling of a file in place of the second, and any other path as it is. Without a
         * project it begins with a slash, which asks for nothing.
         */
        private static String firstSpelling(final String path) {
            final var name = path.substring(path.lastIndexOf('/') + 1);
            return path.startsWith(PROXIED) && !NOT_PROXIED.matcher(path).find() ? projectIn(name) + "/" + name : path;
        }

        /** The project as the name of a file or of its metadata spells it, empty if it gives none. */
        private static String projectIn(final String name) {
            final var file =
                    name.endsWith(Metadata.SUFFIX) ? name.substring(0, name.length() - Metadata.SUFFIX.length()) : name;
            final var end = file.endsWith(".whl") || file.endsWith(".egg") ? file.indexOf('-')
                    : VERSION.matcher(file).results().mapToInt(MatchResult::start).reduce(0, (_, last) -> last);
            return file.substring(0, Math.max(end, 0));
        }

        /** Refuses a project or a file name outside the grammar, and a project that is not normalised. */
        public Distribution {
            // The page's constructor has the checks of a project.
            new Page(project, true);
            if (!isFilename(filename)) {
                throw new IllegalArgumentException("Not the name of a PyPI distribution file");
            }
        }

        @Override
        public String path() {
            return this.project + "/" + this.filename;
        }

        /**
         * Where a client gets this file from nucleus.
         *
         * @param publicUrl
         *            of the repository, ending in a slash
         */
        public String link(final URI publicUrl) {
            return publicUrl + this.path();
        }
    }

    /** The metadata file of a distribution, which a client asks for under the file's name plus {@code .metadata}. */
    record Metadata(String project, String filename) implements PypiFile {

        private static final String SUFFIX = ".metadata";

        /** Refuses what {@link Distribution} refuses. */
        public Metadata {
            new Distribution(project, filename);
        }

        @Override
        public String path() {
            return new Distribution(this.project, this.filename).path() + "/metadata";
        }
    }
}
