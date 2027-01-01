package de.vptr.nucleus.core.p2;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * What a request to a p2 repository asks for: the index of a directory, one of its documents, or an artifact.
 *
 * <p>
 * One configured repository is a tree, with p2 repositories in directories at any depth below its root. A directory is
 * any number of segments, none of them empty or {@code -}, and is written empty for the root, else ending in a slash.
 * In it are {@code p2.index}; {@code content}, {@code artifacts}, {@code compositeContent} and
 * {@code compositeArtifacts}, each as a JAR only; {@code plugins/<id>_<version>.jar},
 * {@code features/<id>_<version>.jar} and {@code binary/<id>_<version>}. An id is letters, digits, {@code .}, {@code _}
 * and {@code -}, and begins with neither {@code .} nor {@code -}. A version is three numbers separated by dots, then an
 * optional qualifier after a further dot, of letters, digits, {@code _} and {@code -}. Any other path asks for none of
 * these.
 */
public sealed interface P2File permits P2File.Index, P2File.Metadata, P2File.Artifact {

    /**
     * Empty for a path outside the grammar.
     *
     * @param path
     *            below the repository, without a leading slash, in canonical form
     */
    static Optional<P2File> of(final String path) {
        final var slash = path.lastIndexOf('/') + 1;
        final var directory = path.substring(0, slash);
        final var file = path.substring(slash);
        if (!isDirectory(directory)) {
            return Optional.empty();
        }
        if (Index.FILE.equals(file)) {
            return Optional.of(new Index(directory));
        }
        // A document's name comes before an artifact, so a directory may be called like a kind.
        return Arrays.stream(Metadata.Name.values()).filter(name -> file.equals(name.file())).findFirst()
                .<P2File>map(name -> new Metadata(directory, name))
                .or(() -> Artifact.of(directory, file).map(P2File.class::cast));
    }

    /** The canonical path, for cache keys and deny rules. */
    String path();

    /** The directory of the p2 repository it belongs to: empty for the root, else ending in a slash. */
    String directory();

    private static boolean isDirectory(final String directory) {
        final var rooted = "/" + directory;
        return rooted.endsWith("/") && !rooted.contains("//") && !rooted.contains("/-/");
    }

    /** The {@code p2.index} of a directory, which tells a client which documents there are. */
    record Index(String directory) implements P2File {

        private static final String FILE = "p2.index";

        /** Refuses a directory outside the grammar. */
        public Index {
            requireDirectory(directory);
        }

        // Here, not beside isDirectory: SpotBugs takes a private method of the interface that only the records call for
        // one that is never called.
        private static void requireDirectory(final String directory) {
            if (!isDirectory(directory)) {
                throw new IllegalArgumentException("Not a directory of a p2 repository");
            }
        }

        /** The request path, which is the path at the upstream too. */
        @Override
        public String path() {
            return this.directory + FILE;
        }
    }

    /** One of the documents of a directory. */
    record Metadata(String directory, Name name) implements P2File {

        /** Refuses a directory outside the grammar. */
        public Metadata {
            Index.requireDirectory(directory);
        }

        /** The request path, which is the path at the upstream too. */
        @Override
        public String path() {
            return this.directory + this.name.file();
        }

        /** The name of the document inside the JAR. */
        public String entry() {
            return this.name.text() + ".xml";
        }

        /** Where an upstream may have the document unpacked. */
        public String xmlPath() {
            return this.directory + this.entry();
        }

        /** The documents that are served. */
        public enum Name {
            /** What can be installed. */
            CONTENT("content"),
            /** The files that can be downloaded, with their checksums. */
            ARTIFACTS("artifacts"),
            /** The other repositories that hold the content. */
            COMPOSITE_CONTENT("compositeContent"),
            /** The other repositories that hold the artifacts. */
            COMPOSITE_ARTIFACTS("compositeArtifacts");

            private final String text;

            Name(final String text) {
                this.text = text;
            }

            /** The name as the file spells it, without an ending. */
            public String text() {
                return this.text;
            }

            private String file() {
                return this.text + ".jar";
            }
        }
    }

    /** One version of a plugin, a feature or a binary. */
    record Artifact(Kind kind, String id, String version, String directory) implements P2File {

        // What is optional is an empty alternative: SpotBugs takes a quantifier after a group that holds one for a
        // ReDoS. DeniedPathForms has a copy of this, of the kinds and of the documents' names.
        private static final String VERSION_REGEX = "[0-9]++\\.[0-9]++\\.[0-9]++(?:\\.[A-Za-z0-9_-]++|)";
        private static final Pattern VERSION = Pattern.compile(VERSION_REGEX);
        private static final Pattern ID = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]*+");
        // Both parts may hold underscores, yet only one split fits: a qualifier holds no dot, so what follows a later
        // underscore cannot hold the two dots that a version needs.
        private static final Pattern ID_AND_VERSION = Pattern.compile("(.*)_(" + VERSION_REGEX + ")");

        /** Refuses an id, a version or a directory outside the grammar. */
        public Artifact {
            if (!ID.matcher(id).matches() || !VERSION.matcher(version).matches()) {
                throw new IllegalArgumentException("Not a version of a p2 artifact");
            }
            Index.requireDirectory(directory);
        }

        /**
         * The kind, the id and the version lead, and the directory follows a segment {@code -}, so that one deny rule
         * covers an artifact in every directory.
         */
        @Override
        public String path() {
            final var leading = this.kind.segment() + "/" + this.id + "/" + this.version;
            return this.directory.isEmpty() ? leading
                    : leading + "/-/" + this.directory.substring(0, this.directory.length() - 1);
        }

        /** The path at the upstream, which is the request path. */
        public String upstreamPath() {
            return this.directory + this.kind.segment() + "/" + this.id + "_" + this.version + this.kind.ending();
        }

        /** What p2 calls the kind in its documents. */
        public String classifier() {
            return this.kind.classifier();
        }

        /** The document of the directory that names the checksums of its artifacts. */
        public Metadata listing() {
            return new Metadata(this.directory, Metadata.Name.ARTIFACTS);
        }

        /** The artifact that a file is, the last segment of the directory being its kind. */
        private static Optional<Artifact> of(final String directory, final String file) {
            for (final var kind : Kind.values()) {
                final var suffix = kind.segment() + "/";
                final var parent = directory.substring(0, Math.max(0, directory.length() - suffix.length()));
                if (directory.equals(parent + suffix) && (parent.isEmpty() || parent.endsWith("/"))
                        && file.endsWith(kind.ending())) {
                    final var parts = ID_AND_VERSION.matcher(file.substring(0, file.length() - kind.ending().length()));
                    return parts.matches() && ID.matcher(parts.group(1)).matches()
                            ? Optional.of(new Artifact(kind, parts.group(1), parts.group(2), parent))
                            : Optional.empty();
                }
            }
            return Optional.empty();
        }

        /** The kinds of artifact. */
        public enum Kind {
            /** A bundle of OSGi. */
            PLUGIN("plugins", "osgi.bundle", ".jar"),
            /** A feature of Eclipse. */
            FEATURE("features", "org.eclipse.update.feature", ".jar"),
            /** Any other file, such as a launcher, which has no ending. */
            BINARY("binary", "binary", "");

            private final String segment;
            private final String classifier;
            private final String ending;

            Kind(final String segment, final String classifier, final String ending) {
                this.segment = segment;
                this.classifier = classifier;
                this.ending = ending;
            }

            /** The segment of a path under which these lie. */
            public String segment() {
                return this.segment;
            }

            /** What p2 calls the kind in its documents. */
            public String classifier() {
                return this.classifier;
            }

            /** The ending of the file's name. */
            public String ending() {
                return this.ending;
            }
        }
    }
}
