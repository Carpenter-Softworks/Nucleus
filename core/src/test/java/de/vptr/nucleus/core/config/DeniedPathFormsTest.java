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

    private static final Map<Format, String> REFUSALS = Map.of(Format.NPM,
            "must be a scope, a package or a full version of one, such as '@example', '@example/lib' or lib/1.4.2; "
                    + "the name or the link of a tarball covers nothing",
            Format.NVD,
            "must be the name of a feed or of its .meta, with a year or modified, such as nvdcve-2.0-2024.json.gz",
            Format.OCI,
            "must be an image's name in lower case, such as example-org/example-image, alone or followed by "
                    + "/manifests/ and a tag, or by /manifests/ or /blobs/ and a full digest in lower case",
            Format.P2,
            "ends in .jar as a file does, which covers nothing; must be plugins/<id>/<version>, or plugins/<id> for "
                    + "every version, and likewise with features or binary",
            Format.PYPI,
            "must start with the project's name in lower case, with a single - in place of each run of -, _ and ., "
                    + "such as zope-interface",
            Format.APT,
            "names a file as its URL does, or a version after =, which covers nothing; must be a package or one "
                    + "version of it as the file name has them, such as libfoo or libfoo/1.2-1");
    private static final Map<Format, String> WARNINGS = Map.of(Format.MAVEN,
            "covers nothing unless the first directory has a dot in its name: write each part of the group as a "
                    + "directory, such as org/example/lib/1.4.2, and nothing of a URL before it",
            Format.OCI,
            "covers nothing unless names of images at the upstream are or begin so: otherwise leave out v2 and the "
                    + "registry's host, write library/ before an official image of Docker Hub, and a tag as in "
                    + "library/debian/manifests/12.1",
            Format.P2,
            "covers nothing unless an id or a directory really has such a name: an artifact is "
                    + "plugins/<id>/<version>, or plugins/<id> for every version, whichever directory it lies in, and "
                    + "likewise with features or binary; the id of a feature has no .feature.group",
            Format.APT,
            "covers nothing unless a package or a directory with indexes has such a name: a package is libfoo, and "
                    + "one version of it libfoo/1.2-1, wherever its file lies");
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
        final var p2 = Stream.concat(
                Arrays.stream(P2File.Metadata.Name.values()).map(name -> new P2File.Metadata("", name)),
                Stream.of("p2.index", "releases/2026-12/content.jar", "plugins/org.example_1.2.0.v20260101-1200.jar",
                        "releases/2026-12/features/org.example_1.2.0.jar", "binary/org.example_launcher_1.2.0")
                        .map(path -> P2File.of(path).orElseThrow()))
                .toList();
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
                        "org/example/lib/1.0-SNAPSHOT/lib-1.0-20260101.120000-1.pom", "org/example/maven-metadata.xml")
                        .map(path -> MavenFile.of(path).orElseThrow().path()));
        final var feed = NvdFile.of("nvdcve-2.0-2024.json.gz").orElseThrow();
        // A feed is cached under its date too, whose colons no rule can hold.
        this.assertRight(Format.NVD, Stream.of(feed.path() + "/2026-01-01T00:00:00Z", feed.meta().path(),
                NvdFile.of("nvdcve-2.0-modified.meta").orElseThrow().feed().path()));
    }

    @ParameterizedTest
    @CsvSource({ "MAVEN, org/example", "NPM, @example", "NPM, lib/-", "OCI, example-org/example-image", "OCI, quay.io",
            "OCI, app/c_d__e--f.g/manifests/v1.0", "OCI, homebrew/core/python/3.12/manifests/3.12.8",
            "OCI, example-org/7zip", "P2, releases/2026-12", "P2, R-4.34-202411201800", "P2, 7.74.1.Final",
            "P2, binary/org.example", "P2, plugins/p2.index", "APT, libfoo", "APT, libfoo/1.2-1", "APT, dists/trixie",
            "APT, foo/1.2-1/-/debian/pool/main/f/foo/foo_1.2-1_amd64.deb", "APT, foo/-/pool/foo.deb" })
    void acceptsRightRule(final Format format, final String path) throws IOException {
        assertEquals(Set.of(path), this.load(format, Assertions::fail, path));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            NPM, lib/-/lib-1.4.2.tgz
            NPM, @scope/name/-/name-1.0.0.tgz
            NPM, lib-1.4.2.tgz
            NPM, lib/1.4.2-rc.tgz
            NPM, lib/1.4
            NPM, lib/v1.4.2
            NPM, example/lib
            NPM, node_modules/lib
            NPM, .hidden
            NVD, nvdcve-2.0-2024.json
            NVD, nvdcve-1.1-2024.json.gz
            NVD, nvdcve-2.0-2024.meta/x
            NVD, nvdcve-2.0-recent.json.gz
            OCI, Example/app
            OCI, app/blobs/sha256:ab
            OCI, app/manifests/sha256:ab
            OCI, app/blobs/sha256:0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F
            OCI, a..b
            OCI, a-_b
            OCI, a_.b
            OCI, a___b
            OCI, -a
            OCI, a_
            P2, plugins/org.example_1.2.0.v1.jar
            P2, releases/2026-12/plugins/org.example_1.2.0.jar
            P2, plugins/org.example/1.2.0.jar
            APT, debian/pool/main/f/foo/foo_1.2-1_amd64.deb
            APT, foo_1.2-1_amd64.deb
            APT, foo=1.2-1
            PYPI, -/files/ab/cd/demo-1.0.tar.gz
            """)
    void refusesWhatCannotCoverAnything(final Format format, final String path) throws IOException {
        this.assertRefused(format, path, Objects.requireNonNull(REFUSALS.get(format)));
    }

    /** The message has to lead to a rule that is right in this format. */
    @ParameterizedTest
    @CsvSource({ "APT, libfoo/1.2-1", "MAVEN, org/example/lib/1.4.2", "NPM, lib/1.4.2", "NVD, nvdcve-2.0-2024.json.gz",
            "OCI, library/debian/manifests/12.1", "P2, plugins/org.example.core/1.2.0.v1",
            "PYPI, zope-interface/zope_interface-8.7.tar.gz" })
    void refusesInEveryFormatWhatIsNoCanonicalPath(final Format format, final String example) throws IOException {
        for (final var path : List.of("lib;1.4", "lib/ü", "/lib", "lib%41", "lib:1.4", "a".repeat(999))) {
            this.assertRefused(format, path, "must be a path within the repository, such as " + example
                    + ", without a leading slash, an empty or a dot segment, == or an @ within a segment, or a colon "
                    + "other than after /sha256 or /sha512, and of ASCII letters, digits and !$&'()+,-./:=@_~ only; a "
                    + "digest alone belongs in deniedDigests");
        }
        assertEquals(Set.of(example), this.load(format, Assertions::fail, example));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            MAVEN, org.example/lib/1.4.2
            MAVEN, org.example
            MAVEN, .hidden/..a/b..
            OCI, v2/example-org/example-image
            OCI, v2/example-org/example-image/manifests/1.4.2
            OCI, docker.io/library/debian
            OCI, example-org/app/1.4.2
            OCI, example-org/app/tags/v1.4
            OCI, library/debian/12
            OCI, library/debian/latest
            OCI, library/node/22-alpine
            OCI, app/blobs/latest
            OCI, app/manifests/1.4/amd64
            P2, releases/2026-12/plugins/org.example
            P2, plugins/org.example/1.2
            P2, plugins/org.example_1.2.0
            P2, org.example
            P2, org.example.core/1.2.0.v1
            P2, features/org.example.feature.group
            P2, features/org.example.feature.jar
            APT, pool/main/f/foo
            APT, debian/pool
            APT, foo_1.2-1_amd64
            APT, foo/1.2-1_amd64
            """)
    void warnsOnceAboutDoubtfulRuleAndKeepsIt(final Format format, final String path) throws IOException {
        final var warnings = new ArrayList<String>();

        assertEquals(Set.of("libfoo", path), this.load(format, warnings::add, "libfoo", path));
        assertEquals(List.of(this.file() + RULE + "1]: " + WARNINGS.get(format)), warnings);
    }

    @Test
    void warnsAlsoIfTheLoadStopsLater() throws IOException {
        final var warnings = new ArrayList<String>();
        Files.writeString(this.file(), yaml(Format.MAVEN, "org.example") + "deniedDigests: [x]\n");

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

        assertEquals(prefixes, this.load(format, Assertions::fail, prefixes.toArray(String[]::new)), format::toString);
    }

    private void assertRefused(final Format format, final String path, final String problem) throws IOException {
        Files.writeString(this.file(), yaml(format, path));

        final var error =
                assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file(), Map.of(), Assertions::fail));
        assertEquals(this.file() + RULE + "0]: " + problem, error.getMessage());
    }

    private Set<String> load(final Format format, final Consumer<String> warnings, final String... paths)
            throws IOException {
        Files.writeString(this.file(), yaml(format, paths));
        return ConfigLoader.load(this.file(), Map.of(), warnings).repositories().getFirst().deniedPaths();
    }

    private Path file() {
        return this.directory.resolve("nucleus.yaml");
    }

    /** One repository, with its deny rules on line 7. */
    private static String yaml(final Format format, final String... paths) {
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
