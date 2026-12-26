package de.vptr.nucleus.core.maven;

import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.DigestAlgorithm;

/**
 * A file of a release or of a timestamped snapshot in a Maven repository: an artifact, a checksum file or a signature.
 *
 * <p>
 * The path is {@code <group…>/<artifact>/<version>/<file>}, at least four segments. In a release the file is
 * {@code <artifact>-<version>}, then {@code -} or {@code .} and at least one more character. A version that is
 * {@code SNAPSHOT} or ends in {@code -SNAPSHOT} has the stamp {@code <yyyyMMdd>.<HHmmss>-<build>} in place of
 * {@code SNAPSHOT} there. Files named {@code SNAPSHOT} and {@code maven-metadata.xml} are no such files. Any other path
 * throws {@link IllegalArgumentException}.
 *
 * @param path
 *            below the repository, without a leading slash, in canonical form: it is sent upstream as it is
 */
public record MavenFile(String path) {

    private static final Pattern SNAPSHOT = Pattern.compile("SNAPSHOT\\z", Pattern.CASE_INSENSITIVE);
    /** Date, time, build number, the separator and one more character. */
    private static final Pattern STAMP = Pattern.compile("\\d{8}\\.\\d{6}-\\d++[-.].", Pattern.DOTALL);

    /** Refuses a path outside the layout. */
    public MavenFile {
        if (!served(path)) {
            throw new IllegalArgumentException("Not a file of a Maven release or timestamped snapshot");
        }
    }

    /**
     * Empty for a path outside the layout.
     *
     * @param path
     *            as for {@link #path()}. It is not checked for empty or dot segments or characters that need an escape
     */
    public static Optional<MavenFile> of(final String path) {
        return served(path) ? Optional.of(new MavenFile(path)) : Optional.empty();
    }

    /** The algorithm of a checksum file, empty for any other file. The last suffix alone decides. */
    Optional<DigestAlgorithm> checksum() {
        return DigestAlgorithm.named(this.suffix());
    }

    boolean signature() {
        return "asc".equals(this.suffix());
    }

    /** What follows the last dot; the layout makes sure that the file name has one or a {@code -}. */
    private String suffix() {
        return this.path.substring(this.path.lastIndexOf('.') + 1);
    }

    private static boolean served(final String path) {
        final var segments = path.split("/", -1);
        final var count = segments.length;
        if (count < 4) {
            return false;
        }
        final var artifact = segments[count - 3];
        final var version = segments[count - 2];
        final var file = segments[count - 1];
        // com/example/maven/metadata/maven-metadata.xml fits the release layout otherwise.
        if (file.startsWith("maven-metadata.xml")) {
            return false;
        }
        return SNAPSHOT.matcher(version).find() ? timestamped(artifact, version, file)
                : released(artifact + "-" + version, file);
    }

    private static boolean released(final String name, final String file) {
        return file.length() > name.length() + 1 && file.startsWith(name)
                && "-.".indexOf(file.charAt(name.length())) >= 0;
    }

    /** Only {@code SNAPSHOT} in upper case, alone or after a {@code -}, has timestamped files. */
    private static boolean timestamped(final String artifact, final String version, final String file) {
        if (!"SNAPSHOT".equals(version) && !version.endsWith("-SNAPSHOT")) {
            return false;
        }
        final var start = artifact + "-" + version.substring(0, version.length() - "SNAPSHOT".length());
        return file.startsWith(start) && STAMP.matcher(file).region(start.length(), file.length()).lookingAt();
    }
}
