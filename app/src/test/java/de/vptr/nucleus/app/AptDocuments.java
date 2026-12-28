package de.vptr.nucleus.app;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;

import de.vptr.nucleus.core.digest.Digest;

/** The documents of apt repositories that the tests put on the mirrors of {@link RepositoryUpstream}. */
final class AptDocuments {

    private AptDocuments() {
    }

    /** What a {@code Packages} index says of a file with this content. */
    static String stanza(final String filename, final byte[] content) {
        return "Package: p\nFilename: %s\nSize: %d\nSHA256: %s\n\n".formatted(filename, content.length,
                Digest.sha256Of(content).hex());
    }

    /** The path of a file by its hash, below the directory of the file of this name. */
    static String byHash(final String name, final byte[] content) {
        return name.substring(0, name.lastIndexOf('/') + 1) + "by-hash/SHA256/" + Digest.sha256Of(content).hex();
    }

    /**
     * Puts a suite in this directory of a mirror, such as {@code apt/dists/stable/}: an {@code InRelease} that nobody
     * signed, which lists these files by their names below the directory, and each of them by its name and by its hash.
     * Returns the {@code InRelease}.
     */
    static byte[] publishSuite(final RepositoryUpstream upstream, final String directory,
            final Map<String, byte[]> indexes) {
        final var listed = indexes.entrySet().stream().map(index -> " %s %d %s\n"
                .formatted(Digest.sha256Of(index.getValue()).hex(), index.getValue().length, index.getKey())).sorted()
                .collect(Collectors.joining());
        final var release = ("-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA256\n\nAcquire-By-Hash: yes\nSHA256:\n"
                + listed + "-----BEGIN PGP SIGNATURE-----\n\nc2lnbmF0dXJl\n-----END PGP SIGNATURE-----\n")
                .getBytes(StandardCharsets.US_ASCII);
        upstream.publish("/" + directory + "InRelease", release);
        indexes.forEach((name, content) -> {
            upstream.publish("/" + directory + name, content);
            upstream.publish("/" + directory + byHash(name, content), content);
        });
        return release;
    }
}
