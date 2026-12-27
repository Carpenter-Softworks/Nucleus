package de.vptr.nucleus.core.oci;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

class OciFileTest {

    private static final String SHA256 = "sha256:" + "0f".repeat(32);
    private static final String SHA512 = "sha512:" + "a9".repeat(64);

    @ParameterizedTest
    @ValueSource(strings = { "a", "0", "nginx", "library/nginx", "a/b/c", "a.b", "a_b", "a__b", "a-b", "a--b", "a---b",
            "a.b_c__d-e/f.g", "blobs", "blobs/blobs", "a/blobs/b", "manifests", "v2" })
    void readsBlobs(final String name) {
        final var path = name + "/blobs/" + SHA256;

        final var file = OciFile.of(path).orElseThrow();

        assertEquals(name, assertInstanceOf(OciFile.Blob.class, file).name());
        assertEquals(path, file.path());
        assertEquals(new OciFile.Blob(name, new Digest(DigestAlgorithm.SHA256, "0f".repeat(32))), file);
    }

    @Test
    void readsSha512Digest() {
        final var path = "a/blobs/" + SHA512;

        final var file = OciFile.of(path).orElseThrow();

        assertEquals(new OciFile.Blob("a", new Digest(DigestAlgorithm.SHA512, "a9".repeat(64))), file);
        assertEquals(path, file.path());
    }

    private static Stream<String> noFiles() {
        final var names =
                Stream.of("", "a..b", "a_-b", "a-_b", "a___b", "a._b", ".a", "a.", "_a", "a_", "-a", "a-", "A", "aB",
                        "a//b", "/a", "a/", "a/.b", "a b", "a%2e", "a:b", "a@b").map(name -> name + "/blobs/" + SHA256);
        final var references = Stream.of("sha256:" + "0".repeat(63), "sha256:" + "0".repeat(65),
                "sha512:" + "0".repeat(127), "sha512:" + "0".repeat(129), "sha512:" + "0".repeat(64),
                "sha256:" + "0".repeat(128), "sha256:" + "0F".repeat(32), "SHA256:" + "0".repeat(64),
                "sha384:" + "0".repeat(96), "sha1:" + "0".repeat(40), "0".repeat(64), "sha256:" + "g".repeat(64),
                SHA256 + "/", "", "uploads/", "latest").map(reference -> "a/blobs/" + reference);
        final var others = Stream.of("", "blobs/" + SHA256, "a/" + SHA256, "a/BLOBS/" + SHA256, "a/manifests/latest",
                "a/manifests/" + SHA256, "a/tags/list", "_catalog", "a/referrers/" + SHA256, "a/blobs", "a/blobs/");
        return Stream.of(names, references, others).flatMap(paths -> paths);
    }

    @ParameterizedTest
    @MethodSource("noFiles")
    void readsNothingElse(final String path) {
        assertEquals(Optional.empty(), OciFile.of(path));
    }

    @Test
    void makesNoBlobOutsideTheGrammar() {
        final var digest = new Digest(DigestAlgorithm.SHA256, "0".repeat(64));
        final var weak = new Digest(DigestAlgorithm.SHA1, "0".repeat(40));

        assertThrows(IllegalArgumentException.class, () -> new OciFile.Blob("A", digest));
        assertThrows(IllegalArgumentException.class, () -> new OciFile.Blob("a", weak));
    }
}
