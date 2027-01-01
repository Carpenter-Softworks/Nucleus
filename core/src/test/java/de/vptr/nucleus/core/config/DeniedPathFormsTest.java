package de.vptr.nucleus.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import de.vptr.nucleus.core.apt.AptFile;
import de.vptr.nucleus.core.maven.MavenFile;
import de.vptr.nucleus.core.npm.NpmFile;
import de.vptr.nucleus.core.nvd.NvdFile;
import de.vptr.nucleus.core.oci.OciFile;
import de.vptr.nucleus.core.p2.P2File;
import de.vptr.nucleus.core.pypi.PypiFile;

class DeniedPathFormsTest {

    private static final String SHA256 = "sha256:" + "0f".repeat(32);
    private static final String SHA512 = "sha512:" + "0f".repeat(64);

    private static final String NOT_A_PATH = "must be a path within the repository, such as org/example/lib/1.4.2, "
            + "without a leading slash, an empty or a dot segment, == or an @ within a segment, or a colon other than "
            + "after /sha256 or /sha512, and of ASCII letters, digits and !$&'()+,-./:=@_~ only; a digest alone "
            + "belongs in deniedDigests";
    private static final Map<Format, String> REFUSALS = Map.of(Format.NPM,
            "must be a scope, a package or a full version of one, such as '@example', '@example/lib' or lib/1.4.2; "
                    + "the name or the link of a tarball covers nothing",
            Format.NVD,
            "must be the name of a feed or of its .meta, with a year or modified, such as nvdcve-2.0-2024.json.gz",
            Format.OCI,
            "must be an image's name in lower case, such as example-org/example-image, alone or followed by "
                    + "/manifests/ and a tag, or by /manifests/ or /blobs/ and a full digest in lower case",
            Format.P2,
            "names a file as its URL does, which covers nothing; must be plugins/<id>/<version>, or plugins/<id> for "
                    + "every version, and likewise with features or binary",
            Format.APT,
            "names a file as its URL does, or a version after =, which covers nothing; must be a package or one "
                    + "version of it as the file name has them, such as libfoo or libfoo/1.2-1");
    private static final Map<Format, String> WARNINGS = Map.of(Format.MAVEN,
            "covers nothing unless the first directory has a dot in its name: write each part of the group as a "
                    + "directory, such as org/example/lib/1.4.2",
            Format.OCI,
            "covers nothing unless the registry has an image of exactly that name: leave out v2 and the registry's "
                    + "host, and write a tag as in example-org/example-image/manifests/1.4.2",
            Format.P2,
            "covers nothing unless an id or a directory is written so: an artifact is plugins/<id>/<version> in every "
                    + "directory, or plugins/<id> for every version, and likewise with features or binary",
            Format.APT,
            "covers no package, only indexes in a directory of that name: a package is libfoo or libfoo/1.2-1, "
                    + "wherever its file lies");
    /** Where {@link #yaml} has its rules. */
    private static final String RULE = ":7: repositories.one.deniedPaths[";

    @TempDir
    private Path directory;

    /** What an adapter can cache, so a rule for it or for anything above it is right. */
    @Test
    void acceptsEveryPrefixOfWhatTheFormatsCache() throws IOException {
        final var npm = Stream
                .of("lib", "JSONStream", "-", "@scope/name", "lib/-/lib-1.4.2.tgz",
                        "@scope/name/-/name-1.0.0-rc.1+build.5.tgz")
                .flatMap(path -> Stream.of("", "application/vnd.npm.install-v1+json")
                        .map(accept -> NpmFile.of(path, accept).orElseThrow()))
                .toList();
        final var oci = Stream.of("example-org/example-image/manifests/1.4.2", "library/debian/manifests/12.1",
                "library/debian/manifests/" + SHA256, "a__b/c--d/e.f_g/blobs/" + SHA256, "app/blobs/" + SHA512,
                "app/manifests/_Latest").map(path -> OciFile.of(path).orElseThrow()).toList();
        final var p2 = Stream
                .of("p2.index", "releases/2026-12/content.jar", "releases/2026-12/artifacts.jar",
                        "plugins/org.example_1.2.0.v20260101-1200.jar",
                        "releases/2026-12/features/org.example_1.2.0.jar", "binary/org.example_launcher_1.2.0")
                .map(path -> P2File.of(path).orElseThrow()).toList();
        final var apt = Stream
                .of("debian/dists/trixie/InRelease",
                        "debian/dists/trixie/main/binary-amd64/by-hash/SHA256/" + "0f".repeat(32),
                        "debian/pool/main/f/foo/foo_1.2-1_amd64.deb", "debian/pool/main/libf/libfoo.deb")
                .map(path -> AptFile.of(path).orElseThrow()).toList();
        final var pypi = Stream
                .of("zope-interface", "zope-interface/zope_interface-8.7.tar.gz",
                        "zope-interface/zope_interface-8.7-py3-none-any.whl.metadata")
                .flatMap(path -> Stream.of("", PypiFile.JSON_TYPE)
                        .map(accept -> PypiFile.of(path, accept).orElseThrow()))
                .toList();
        assertEquals(kinds(NpmFile.class), classes(npm));
        assertEquals(kinds(OciFile.class), classes(oci));
        assertEquals(kinds(P2File.class), classes(p2));
        // An index by its name is cached by its hash.
        assertEquals(kinds(AptFile.class).stream().filter(kind -> kind != AptFile.NamedIndex.class)
                .collect(Collectors.toSet()), classes(apt));
        assertEquals(kinds(PypiFile.class), classes(pypi));

        this.assertRight(Format.NPM, npm.stream().map(NpmFile::path));
        this.assertRight(Format.OCI, oci.stream().map(OciFile::path));
        this.assertRight(Format.P2, p2.stream().map(P2File::path));
        this.assertRight(Format.APT, apt.stream().flatMap(file -> file instanceof final AptFile.Deb deb
                ? Stream.of(deb.path(), deb.unverifiedPath()) : Stream.of(file.path())));
        this.assertRight(Format.PYPI, pypi.stream().map(PypiFile::path));
        this.assertRight(Format.MAVEN,
                Stream.of("org/example/lib_2.13/1.4.2/lib_2.13-1.4.2.jar",
                        "org/example/lib/1.0-SNAPSHOT/lib-1.0-20260101.120000-1.pom", "org/example/maven-metadata.xml",
                        "org/example/lib/maven-metadata.xml.sha1")
                        .map(path -> MavenFile.of(path).orElseThrow().path()));
        final var feed = NvdFile.of("nvdcve-2.0-2024.json.gz").orElseThrow();
        // A feed is cached under its date too, whose colons no rule can hold.
        this.assertRight(Format.NVD, Stream.of(feed.path() + "/2026-01-01T00:00:00Z", feed.meta().path(),
                NvdFile.of("nvdcve-2.0-modified.meta").orElseThrow().feed().path()));
    }

    @ParameterizedTest
    @CsvSource({ "maven, org/example", "npm, @example", "npm, lib/-", "oci, example-org/example-image", "oci, quay.io",
            "oci, app/c_d__e--f.g/manifests/v1.0", "p2, releases/2026-12", "p2, binary/org.example",
            "p2, plugins/p2.index", "apt, libfoo", "apt, libfoo/1.2-1", "apt, dists/trixie",
            "apt, foo/1.2-1/-/debian/pool/main/f/foo/foo_1.2-1_amd64.deb", "apt, foo/-/pool/foo.deb" })
    void acceptsRightRule(final String format, final String path) throws IOException {
        assertEquals(Set.of(path), this.load(format, Assertions::fail, path));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            npm, lib/-/lib-1.4.2.tgz
            npm, @scope/name/-/name-1.0.0.tgz
            npm, lib-1.4.2.tgz
            npm, lib/1.4.2-rc.tgz
            npm, lib/1.4
            npm, lib/v1.4.2
            npm, example/lib
            npm, node_modules/lib
            npm, .hidden
            nvd, nvdcve-2.0-2024.json
            nvd, nvdcve-1.1-2024.json.gz
            nvd, nvdcve-2.0-2024.meta/x
            oci, Example/app
            oci, app/blobs/sha256:ab
            oci, app/manifests/sha256:ab
            oci, a..b
            oci, a-_b
            oci, a_.b
            oci, a___b
            oci, -a
            oci, a_
            p2, plugins/org.example_1.2.0.v1.jar
            p2, releases/2026-12/plugins/org.example_1.2.0.jar
            apt, debian/pool/main/f/foo/foo_1.2-1_amd64.deb
            apt, foo_1.2-1_amd64.deb
            apt, foo=1.2-1
            """)
    void refusesWhatCannotCoverAnything(final String format, final String path) throws IOException {
        this.assertRefused(format, path,
                Objects.requireNonNull(REFUSALS.get(Format.valueOf(format.toUpperCase(Locale.ROOT)))));
    }

    @ParameterizedTest
    @EnumSource
    void refusesInEveryFormatWhatIsNoCanonicalPath(final Format format) throws IOException {
        for (final var path : List.of("lib;1.4", "lib/ü", "/lib", "lib%41", "a".repeat(999))) {
            this.assertRefused(format.toString(), path, NOT_A_PATH);
        }
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            maven, org.example/lib/1.4.2
            maven, org.example
            oci, v2/example-org/example-image
            oci, docker.io/library/debian
            oci, example-org/app/1.4.2
            oci, example-org/app/tags/v1.4
            oci, app/blobs/latest
            oci, app/manifests/1.4/amd64
            p2, releases/2026-12/plugins/org.example
            p2, plugins/org.example/1.2
            p2, plugins/org.example_1.2.0
            apt, pool/main/f/foo
            apt, debian/pool
            """)
    void warnsOnceAboutDoubtfulRuleAndKeepsIt(final String format, final String path) throws IOException {
        final var warnings = new ArrayList<String>();

        assertEquals(Set.of("libfoo", path), this.load(format, warnings::add, "libfoo", path));
        assertEquals(
                List.of(this.file() + RULE + "1]: " + WARNINGS.get(Format.valueOf(format.toUpperCase(Locale.ROOT)))),
                warnings);
    }

    @Test
    void warnsAlsoIfTheLoadStopsLater() throws IOException {
        final var warnings = new ArrayList<String>();
        Files.writeString(this.file(), yaml("maven", "org.example") + "deniedDigests: [x]\n");

        assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file(), Map.of(), warnings::add));
        assertEquals(List.of(this.file() + RULE + "0]: " + WARNINGS.get(Format.MAVEN)), warnings);
    }

    /** The paths and what lies above each, by whole segments. */
    private void assertRight(final Format format, final Stream<String> paths) throws IOException {
        final var prefixes = paths.flatMap(path -> {
            final var segments = path.split("/", -1);
            return IntStream.rangeClosed(1, segments.length)
                    .mapToObj(count -> String.join("/", Arrays.copyOf(segments, count)));
        }).filter(prefix -> !prefix.matches(".*T\\d\\d:.*")).collect(Collectors.toCollection(LinkedHashSet::new));

        assertEquals(prefixes, this.load(format.toString(), Assertions::fail, prefixes.toArray(String[]::new)),
                format::toString);
    }

    private void assertRefused(final String format, final String path, final String problem) throws IOException {
        Files.writeString(this.file(), yaml(format, path));

        final var error =
                assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file(), Map.of(), Assertions::fail));
        assertEquals(this.file() + RULE + "0]: " + problem, error.getMessage());
    }

    private Set<String> load(final String format, final Consumer<String> warnings, final String... paths)
            throws IOException {
        Files.writeString(this.file(), yaml(format, paths));
        return ConfigLoader.load(this.file(), Map.of(), warnings).repositories().getFirst().deniedPaths();
    }

    private Path file() {
        return this.directory.resolve("nucleus.yaml");
    }

    /** One repository, with its deny rules on line 7. */
    private static String yaml(final String format, final String... paths) {
        return """
                repositories:
                  one:
                    format: %s
                    publicUrl: https://one.example.org/
                    access: [anonymous]
                    upstreams: [{url: https://upstream.example.net/}]
                    deniedPaths: ['%s']
                store: {directory: /var/lib/nucleus, quota: 200 GiB}
                """.formatted(format, String.join("', '", paths));
    }

    private static Set<Class<?>> kinds(final Class<?> type) {
        return Set.of(type.getPermittedSubclasses());
    }

    private static Set<Class<?>> classes(final List<?> files) {
        return files.stream().<Class<?>>map(Object::getClass).collect(Collectors.toSet());
    }
}
