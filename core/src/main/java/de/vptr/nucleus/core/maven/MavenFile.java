package de.vptr.nucleus.core.maven;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.DigestAlgorithm;

/**
 * A file that a Maven repository serves: of a release or of a timestamped snapshot an artifact, a checksum file or a
 * signature; and the metadata of any directory with its checksum files.
 *
 * <p>
 * A release or snapshot file has the path {@code <group…>/<artifact>/<version>/<file>}, at least four segments. In a
 * release the file is {@code <artifact>-<version>}, then {@code -} or {@code .} and at least one more character. A
 * version that is {@code SNAPSHOT} or ends in {@code -SNAPSHOT} has the stamp {@code <yyyyMMdd>.<HHmmss>-<build>} in
 * place of {@code SNAPSHOT} there. Files named {@code SNAPSHOT} are no such files, and a version that ends in
 * {@code snapshot} in another form, such as {@code 1-snapshot} or {@code 1.SNAPSHOT}, has none.
 *
 * <p>
 * Metadata is {@code maven-metadata.xml} below at least one directory. Its checksum files add {@code .} and the
 * {@link DigestAlgorithm#label()} of an algorithm. No other file whose name starts with {@code maven-metadata.xml} is
 * served.
 *
 * <p>
 * Any other path throws {@link IllegalArgumentException}.
 *
 * @param path
 *            below the repository, without a leading slash, in canonical form: it is sent upstream as it is, but for a
 *            checksum file of metadata, which is never requested for a client
 */
public record MavenFile(String path) {

    private static final String METADATA = "maven-metadata.xml";
    private static final Pattern SNAPSHOT = Pattern.compile("SNAPSHOT\\z", Pattern.CASE_INSENSITIVE);
    /** Date, time, build number, the separator and one more character. */
    private static final Pattern STAMP = Pattern.compile("\\d{8}\\.\\d{6}-\\d++[-.].", Pattern.DOTALL);

    /** Refuses a path outside the layout. */
    public MavenFile {
        if (!served(path)) {
            throw new IllegalArgumentException("Not a file that a Maven repository serves");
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

    /**
     * The algorithm of a checksum file of metadata, which nucleus computes from the metadata instead of passing on the
     * mirror's. Empty for the metadata itself and for every other file.
     */
    public Optional<DigestAlgorithm> computedChecksum() {
        // The suffix of the metadata itself names no algorithm.
        return this.metadata() ? this.checksum() : Optional.empty();
    }

    /** Whether this is metadata or one of its checksum files. */
    boolean metadata() {
        return metadataName(this.path.substring(this.path.lastIndexOf('/') + 1));
    }

    /** The path of the content that answers for this file: of a checksum file of metadata, the metadata's. */
    String contentPath() {
        return this.computedChecksum()
                .map(algorithm -> this.path.substring(0, this.path.length() - algorithm.label().length() - 1))
                .orElse(this.path);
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
        final var file = segments[count - 1];
        // Before the layout of a release, which com/example/maven/metadata/maven-metadata.xml fits too.
        if (file.startsWith(METADATA)) {
            return count > 1 && metadataName(file);
        }
        if (count < 4) {
            return false;
        }
        final var artifact = segments[count - 3];
        final var version = segments[count - 2];
        return SNAPSHOT.matcher(version).find() ? timestamped(artifact, version, file)
                : released(artifact + "-" + version, file);
    }

    /** Whether metadata or one of its checksum files goes by this name. */
    private static boolean metadataName(final String file) {
        return METADATA.equals(file) || Arrays.stream(DigestAlgorithm.values())
                .anyMatch(algorithm -> file.equals(METADATA + "." + algorithm.label()));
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
