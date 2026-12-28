package de.vptr.nucleus.core.apt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

class AptFileTest {

    private static final String SHA256 = "0f".repeat(32);
    private static final String SHA512 = "a9".repeat(64);

    @ParameterizedTest
    @CsvSource({
            // Debian, its security archive and docker's pool below dists
            "pool/main/a/apt/apt_3.0.4_amd64.deb, apt, 3.0.4",
            "pool/updates/main/o/openssl/openssl_3.5.1-1+deb13u1_amd64.deb, openssl, 3.5.1-1+deb13u1",
            "linux/debian/dists/trixie/pool/stable/amd64/docker-ce_5~trixie_amd64.deb, docker-ce, 5~trixie",
            // flat
            "alloy-1.23.0-1.amd64.deb, alloy, 1.23.0-1.amd64",
            "amd64/kubectl_1:551.0.0-0_amd64.deb, kubectl, 1:551.0.0-0", "foo_-_amd64.deb, foo, -", "foo.deb, foo,",
            "-/foo.deb, foo,", "foo_.deb, foo,", "foo__amd64.deb, foo,", "foo_1.deb, foo, 1", "foo-bar.deb, foo-bar,",
            "foo-bar-2.deb, foo-bar, 2", "a-b_1-2_all.deb, a-b, 1-2", "by-hash/SHA256/x.deb, x," })
    void readsPackages(final String path, final String name, final String version) {
        assertDeb(path, name, Optional.ofNullable(version));
    }

    private static void assertDeb(final String path, final String name, final Optional<String> version) {
        final var deb = assertInstanceOf(AptFile.Deb.class, AptFile.of(path).orElseThrow());

        assertEquals(new AptFile.Deb(name, version, path), deb);
        assertEquals(path, deb.upstreamPath());
        assertEquals(name + version.map(text -> "/" + text).orElse("") + "/-/" + path, deb.path());
        assertEquals(deb.path() + "/unverified", deb.unverifiedPath());
    }

    @Test
    void readsPackageNamesOfTheLargestLength() {
        assertDeb("a".repeat(251) + ".deb", "a".repeat(251), Optional.empty());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "/", "pool/", "dists/trixie/", ".deb", "_1_amd64.deb", "-1.deb", "..deb", "...deb",
            "._1.deb", ".._1.deb", "a_._x.deb", "a_.._x.deb", "dists/trixie/.deb", "Packages.diff/Index",
            "dists/trixie/main/binary-amd64/Packages.diff/Index", "a.diff", "x.diff/foo_1.deb", "Packages.bz2",
            "dists/trixie/main/binary-amd64/Packages.bz2", "Packages.lzma", "Packages.gz.asc", "dists", "a/dists",
            "dists/InRelease", "dists/trixie", "a/dists/Packages" })
    void readsNothingElse(final String path) {
        assertEquals(Optional.empty(), AptFile.of(path));
    }

    @Test
    void readsNoLongerPackageName() {
        assertEquals(Optional.empty(), AptFile.of("a".repeat(252) + ".deb"));
        assertEquals(Optional.empty(), AptFile.of("dists/a/" + "a".repeat(252) + ".deb"));
    }

    @ParameterizedTest
    @CsvSource({ "'', ''", "debian/, debian/", "apt/repo/, apt/repo/" })
    void readsReleasesOfFlatRepositories(final String directory, final String root) {
        assertRelease(directory + "InRelease", directory);
        final var index = assertInstanceOf(AptFile.NamedIndex.class, AptFile.of(root + "Packages").orElseThrow());
        assertEquals(root, index.hashed(new Digest(DigestAlgorithm.SHA256, SHA256)).root());
    }

    @ParameterizedTest
    @ValueSource(strings = { "dists/trixie/", "debian-security/dists/trixie-security/", "linux/debian/dists/trixie/",
            "dists/dists/", "a/dists/b/" })
    void readsReleasesOfSuites(final String directory) {
        assertRelease(directory + "InRelease", directory);
    }

    private static void assertRelease(final String path, final String directory) {
        assertEquals(Optional.of(new AptFile.Release(directory)), AptFile.of(path));
        assertEquals(path, AptFile.of(path).orElseThrow().path());
        assertEquals(path, AptFile.of(path).orElseThrow().upstreamPath());
    }

    @ParameterizedTest
    @CsvSource({ "dists/trixie/, main/binary-amd64/Packages, '', true",
            "debian/dists/trixie/, main/binary-amd64/Packages.gz, debian/, true",
            "dists/trixie/, main/binary-amd64/Packages.xz, '', true", "dists/trixie/, Packages, '', true",
            "dists/a/, updates/InRelease, '', false", "dists/a/, dists, '', false",
            "dists/a/, b/dists/c/Packages, '', true", "dists/a/, main/source/Sources.bz2, '', false",
            "dists/a/, main/by-hash, '', false", "dists/a/, main/by-hash/SHA256, '', false", "'', Release, '', false",
            "flat/, Packages.gz, flat/, true", "flat/, Release.gpg, flat/, false", "'', InRelease.old, '', false" })
    void readsIndexesByName(final String directory, final String name, final String root, final boolean packages) {
        final var path = directory + name;

        final var index = assertInstanceOf(AptFile.NamedIndex.class, AptFile.of(path).orElseThrow());

        assertEquals(new AptFile.NamedIndex(new AptFile.Release(directory), name), index);
        assertEquals(path, index.path());
        assertEquals(path, index.upstreamPath());
        assertEquals(packages, index.listsPackages());
        final var hashed = index.hashed(new Digest(DigestAlgorithm.SHA256, SHA256));
        assertEquals(path.substring(0, path.lastIndexOf('/') + 1) + "by-hash/SHA256/" + SHA256, hashed.path());
        assertEquals(Optional.of(hashed), AptFile.of(hashed.path()));
        assertEquals(root, hashed.root());
    }

    @ParameterizedTest
    @CsvSource({ "dists/trixie/main/binary-amd64/, '', true",
            "linux/debian/dists/trixie/stable/binary-arm64/, linux/debian/, true", "dists/trixie/main/i18n/, '', false",
            "dists/trixie/binary-all/x/, '', false", "dists/trixie/, '', false", "'', '', true", "flat/, flat/, true",
            "binary-amd64/, binary-amd64/, true" })
    void readsIndexesByHash(final String directory, final String root, final boolean packages) {
        for (final var digest : new Digest[] { new Digest(DigestAlgorithm.SHA256, SHA256),
                new Digest(DigestAlgorithm.SHA512, SHA512) }) {
            final var path = directory + "by-hash/" + digest.algorithm().name() + "/" + digest.hex();

            final var index = assertInstanceOf(AptFile.HashedIndex.class, AptFile.of(path).orElseThrow());

            assertEquals(new AptFile.HashedIndex(directory, digest), index);
            assertEquals(path, index.path());
            assertEquals(path, index.upstreamPath());
            assertEquals(root, index.root());
            assertEquals(packages, index.mayListPackages());
        }
    }

    private static Stream<String> noHashes() {
        return Stream
                .of("SHA256/" + "0F".repeat(32), "SHA256/" + "0".repeat(63), "SHA256/" + "0".repeat(65),
                        "SHA512/" + "0".repeat(64), "SHA256/" + SHA512, "sha256/" + SHA256, "SHA1/" + "0".repeat(40),
                        "MD5Sum/" + "0".repeat(32), "SHA256/InRelease", "SHA256/Packages")
                .flatMap(hash -> Stream.of("by-hash/" + hash, "dists/a/main/binary-amd64/by-hash/" + hash));
    }

    @ParameterizedTest
    @MethodSource("noHashes")
    void readsNoOtherHash(final String path) {
        assertEquals(Optional.empty(), AptFile.of(path));
    }

    /** A segment that only ends in by-hash is another name. */
    @Test
    void readsOtherDirectoriesByName() {
        assertInstanceOf(AptFile.NamedIndex.class, AptFile.of("x-by-hash/SHA256/" + SHA256).orElseThrow());
    }

    @Test
    void givesNoHashedIndexOfAnotherAlgorithm() {
        final var weak = new Digest(DigestAlgorithm.SHA1, "0".repeat(40));

        assertThrows(IllegalArgumentException.class, () -> new AptFile.HashedIndex("", weak));
    }

    @Test
    void givesEveryFileItsOwnPath() {
        final var requests = Stream.of("foo.deb", "-/foo.deb", "foo_-_amd64.deb", "-/foo_-_amd64.deb", "foo_1.deb",
                "1/foo.deb", "1/-/foo.deb", "-/1/foo.deb", "foo/-/foo.deb", "InRelease", "dists/a/InRelease",
                "by-hash/SHA256/" + SHA256).toList();

        final var paths = requests.stream().map(path -> AptFile.of(path).orElseThrow())
                .flatMap(file -> file instanceof final AptFile.Deb deb ? Stream.of(deb.path(), deb.unverifiedPath())
                        : Stream.of(file.path()))
                .toList();

        assertEquals(paths.size(), paths.stream().distinct().count());
    }

    @ParameterizedTest
    @CsvSource({ "'', pool/main/a/apt/apt_1_all.deb, pool/main/a/apt/apt_1_all.deb",
            "debian/, pool/a_1~b+c.deb, debian/pool/a_1~b+c.deb", "'', ./a_1.deb, a_1.deb",
            "flat/, ././a_1.deb, flat/a_1.deb", "'', @scope/a.deb, @scope/a.deb" })
    void namesListedPackages(final String root, final String filename, final String path) {
        assertEquals(AptFile.of(path), AptFile.listed(root, filename).map(AptFile.class::cast));
        assertEquals(path, AptFile.listed(root, filename).orElseThrow().upstreamPath());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "./", "/a.deb", ".//a.deb", "a//b.deb", "../a.deb", "a/../b.deb", "a/./b.deb",
            "a%2eb.deb", "a%7e.deb", "a%25.deb", "a%.deb", "@s%2fa.deb", "a b.deb", "a;b.deb", "a?b.deb", "a#b.deb",
            "ä.deb", "a.deb/", "Packages", "InRelease", "x.diff/a.deb", ".deb", "http://example.org/a.deb" })
    void namesNoOtherPackage(final String filename) {
        assertEquals(Optional.empty(), AptFile.listed("", filename));
    }
}
