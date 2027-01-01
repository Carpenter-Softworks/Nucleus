package de.vptr.nucleus.core.oci;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/**
 * What a request to an OCI repository asks for: a blob of an image, by its digest, or a manifest, by its tag or digest.
 *
 * <p>
 * The last two segments of a path are the kind and the reference, everything before them is the name of the image, so a
 * name that contains a part {@code blobs} or {@code manifests} is read as such. A name is parts separated by slashes; a
 * part is lower-case letters and digits, in groups that are separated by {@code .}, {@code _}, {@code __} or hyphens. A
 * digest is {@code sha256:} and 64, or {@code sha512:} and 128 lower-case hex digits. A tag is a letter, a digit or
 * {@code _}, followed by at most 127 letters, digits, {@code .}, {@code _} or hyphens. A blob's path is
 * {@code <name>/blobs/<digest>}, a manifest's {@code <name>/manifests/<digest>} or {@code <name>/manifests/<tag>}. Any
 * other path asks for nothing.
 */
public sealed interface OciFile permits OciFile.Blob, OciFile.Manifest {

    /**
     * Empty for a path that is not that of a blob or a manifest.
     *
     * @param below
     *            the path below the repository's request path, without a leading slash, in canonical form
     */
    static Optional<OciFile> of(final String below) {
        final var last = below.lastIndexOf('/');
        final var separator = below.lastIndexOf('/', last - 1);
        if (separator < 0) {
            return Optional.empty();
        }
        final var name = below.substring(0, separator);
        final var reference = below.substring(last + 1);
        if (!Blob.isName(name)) {
            return Optional.empty();
        }
        return switch (below.substring(separator + 1, last)) {
            case Blob.KIND -> Blob.DIGEST.matcher(reference).matches()
                    ? Optional.of(new Blob(name, Blob.digest(reference))) : Optional.empty();
            case Manifest.KIND ->
                Manifest.isReference(reference) ? Optional.of(new Manifest(name, reference)) : Optional.empty();
            default -> Optional.empty();
        };
    }

    /**
     * The canonical path for cache keys, which is also the path at a registry below {@code v2/}.
     */
    String path();

    /** The name of the image. */
    String name();

    /**
     * The content of this digest, such as a layer or a configuration of an image.
     *
     * @param digest
     *            SHA-256 or SHA-512
     */
    record Blob(String name, Digest digest) implements OciFile {

        private static final String KIND = "blobs";
        // A name is checked by what stands between its groups of letters and digits: as one expression it would repeat
        // a group that holds a quantifier, which SpotBugs takes for a ReDoS. DeniedPathForms has copies.
        private static final Pattern GROUP = Pattern.compile("[a-z0-9]++");
        private static final Pattern SEPARATOR = Pattern.compile("[./]|__?+|-++");
        private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}|sha512:[0-9a-f]{128}");

        /** Refuses a name outside the grammar and a digest of another algorithm. */
        public Blob {
            if (!isName(name) || !DIGEST.matcher(digest.toString()).matches()) {
                throw new IllegalArgumentException("Not a blob of an OCI image");
            }
        }

        /** Nothing stands before the first group and after the last one, and one separator between two. */
        private static boolean isName(final String name) {
            final var between = GROUP.split(name, -1);
            final var last = between.length - 1;
            // Without any group there is one piece only, also for the empty name.
            return last > 0 && between[0].isEmpty() && between[last].isEmpty()
                    && Arrays.stream(between, 1, last).allMatch(text -> SEPARATOR.matcher(text).matches());
        }

        @Override
        public String path() {
            return this.name + "/" + KIND + "/" + this.digest;
        }

        /** Of a text that {@code DIGEST} matches, whose prefixes are equally long. */
        private static Digest digest(final String reference) {
            return new Digest(reference.startsWith("sha256:") ? DigestAlgorithm.SHA256 : DigestAlgorithm.SHA512,
                    reference.substring("sha256:".length()));
        }
    }

    /**
     * The description of an image, or the list of those of its platforms.
     *
     * @param reference
     *            a tag, or a digest as the text of a path. A tag has no colon, so the two cannot be confused
     */
    record Manifest(String name, String reference) implements OciFile {

        private static final String KIND = "manifests";
        // DeniedPathForms has a copy.
        private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,127}+");

        /** Refuses a name and a reference outside the grammar. */
        public Manifest {
            if (!Blob.isName(name) || !isReference(reference)) {
                throw new IllegalArgumentException("Not a manifest of an OCI image");
            }
        }

        private static boolean isReference(final String reference) {
            return TAG.matcher(reference).matches() || Blob.DIGEST.matcher(reference).matches();
        }

        /** The digest that the reference names, empty for a tag. */
        public Optional<Digest> digest() {
            return Blob.DIGEST.matcher(this.reference).matches() ? Optional.of(Blob.digest(this.reference))
                    : Optional.empty();
        }

        @Override
        public String path() {
            return this.name + "/" + KIND + "/" + this.reference;
        }
    }
}
