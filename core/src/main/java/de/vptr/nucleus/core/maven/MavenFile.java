package de.vptr.nucleus.core.maven;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.DigestAlgorithm;

/**
 * A file of a release in a Maven repository: an artifact, a checksum file or a signature.
 *
 * <p>
 * The path is {@code <group…>/<artifact>/<version>/<file>}, at least four segments, none empty. The file is
 * {@code <artifact>-<version>}, then {@code -} or {@code .} and at least one more character. Snapshots and
 * {@code maven-metadata.xml} are no such files. Any other path throws {@link IllegalArgumentException}.
 *
 * @param path
 *            below the repository, without a leading slash, in canonical form: it is sent upstream as it is
 */
public record MavenFile(String path) {

    private static final Pattern SNAPSHOT = Pattern.compile("SNAPSHOT\\z", Pattern.CASE_INSENSITIVE);

    /** Refuses a path outside the release layout. */
    public MavenFile {
        if (!released(path)) {
            throw new IllegalArgumentException("Not a file of a Maven release");
        }
    }

    /**
     * Empty for a path outside the release layout.
     *
     * @param path
     *            as for {@link #path()}. It is not checked for dot segments or characters that need an escape
     */
    public static Optional<MavenFile> of(final String path) {
        return released(path) ? Optional.of(new MavenFile(path)) : Optional.empty();
    }

    /** The algorithm of a checksum file, empty for any other file. The last suffix alone decides. */
    Optional<DigestAlgorithm> checksum() {
        return switch (this.suffix()) {
            case "md5" -> Optional.of(DigestAlgorithm.MD5);
            case "sha1" -> Optional.of(DigestAlgorithm.SHA1);
            case "sha256" -> Optional.of(DigestAlgorithm.SHA256);
            case "sha512" -> Optional.of(DigestAlgorithm.SHA512);
            default -> Optional.empty();
        };
    }

    boolean signature() {
        return "asc".equals(this.suffix());
    }

    /** What follows the last dot; the layout makes sure that the file name has one or a {@code -}. */
    private String suffix() {
        return this.path.substring(this.path.lastIndexOf('.') + 1);
    }

    private static boolean released(final String path) {
        final var segments = path.split("/", -1);
        final var count = segments.length;
        if (count < 4 || Arrays.stream(segments).anyMatch(String::isEmpty)) {
            return false;
        }
        final var version = segments[count - 2];
        final var file = segments[count - 1];
        final var name = segments[count - 3] + "-" + version;
        return !SNAPSHOT.matcher(version).find()
                // com/example/maven/metadata/maven-metadata.xml fits the layout otherwise.
                && !file.startsWith("maven-metadata.xml") && file.length() > name.length() + 1 && file.startsWith(name)
                && "-.".indexOf(file.charAt(name.length())) >= 0;
    }
}
