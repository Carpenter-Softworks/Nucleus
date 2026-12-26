package de.vptr.nucleus.core.npm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class NpmFileTest {

    private static final String ABBREVIATED =
            "application/vnd.npm.install-v1+json; q=1.0, application/json; q=0.8, */*";

    @ParameterizedTest
    @ValueSource(strings = { "lodash", "-", "A.b_c-1", "1", "@types/node", "@-/-", "@A1._-/x.y", "a-1" })
    void packageDocument(final String name) {
        assertEquals(Optional.of(new NpmFile.Metadata(name, false)), NpmFile.of(name, ""));
    }

    @ParameterizedTest
    @CsvSource({ "lodash/-/lodash-4.17.21.tgz, lodash, 4.17.21", "a-1/-/a-1-2.0.0.tgz, a-1, 2.0.0",
            "-/-/--1.0.0.tgz, -, 1.0.0", "@types/node/-/node-22.1.0.tgz, @types/node, 22.1.0",
            "@s/-/-/--1.0.0.tgz, @s/-, 1.0.0", "a/-/a-10.20.30.tgz, a, 10.20.30",
            "a/-/a-1.0.0-rc.1-x.tgz, a, 1.0.0-rc.1-x", "a/-/a-1.0.0+build.5-x.tgz, a, 1.0.0+build.5-x",
            "a/-/a-1.0.0-beta+exp.sha.5114f85.tgz, a, 1.0.0-beta+exp.sha.5114f85" })
    void tarball(final String path, final String name, final String version) {
        assertEquals(Optional.of(new NpmFile.Tarball(name, version)), NpmFile.of(path, ABBREVIATED));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "lodash/", "lodash/4.17.21", "lodash/latest", "-/ping",
            "-/npm/v1/security/advisories/bulk", "a~b", "a!", "a'", "a(1)", "a*", ".a", "_a", "@", "@scope", "@scope/",
            "@/name", "@.s/name", "@s/.name", "scope/name", "@a/b/c", "a/b/c", "/lodash", "lodash/-/full", "lodash/-/",
            "lodash/-/other-1.0.0.tgz", "lodash/-/lodash1.0.0.tgz", "lodash/-/lodash-1.0.0",
            "lodash/-/lodash-1.0.0.tar.gz", "lodash/-/lodash-.tgz", "lodash/-/lodash-1.0.tgz",
            "lodash/-/lodash-1.0.0.0.tgz", "lodash/-/lodash-v1.0.0.tgz", "lodash/-/lodash-1.0.0-.tgz",
            "lodash/-/lodash-1.0.0+.tgz", "lodash/-/lodash-1.0.0+a+b.tgz", "lodash/-/lodash-1.0.0_1.tgz",
            "express/-/express-3.0.0rc3.tgz", "lodash/-/lodash-1.0.0/x.tgz", "lodash/-/lodash-1.0.0.tgz/",
            "a/-/b/-/b-1.0.0.tgz", "@types/node/-/@types/node-1.0.0.tgz", "@scope/-/scope-1.0.0.tgz" })
    void neither(final String path) {
        assertEquals(Optional.empty(), NpmFile.of(path, ""));
    }

    @ParameterizedTest
    @ValueSource(strings = { "application/vnd.npm.install-v1+json", ABBREVIATED, "APPLICATION/VND.NPM.INSTALL-V1+JSON",
            "application/vnd.npm.install-v1+json; q=0", "text/html,application/vnd.npm.install-v1+json" })
    void abbreviatedIfAccepted(final String accept) {
        assertEquals(Optional.of(new NpmFile.Metadata("a", true)), NpmFile.of("a", accept));
    }

    @ParameterizedTest
    @ValueSource(strings = { "application/json", "*/*", "", "application/vnd.npm.install-v2+json" })
    void fullOtherwise(final String accept) {
        assertEquals(Optional.of(new NpmFile.Metadata("a", false)), NpmFile.of("a", accept));
    }

    @ParameterizedTest
    @CsvSource({ "lodash, lodash, lodash", "@types/node, @types%2fnode, node" })
    void paths(final String name, final String upstream, final String unscoped) {
        final var full = new NpmFile.Metadata(name, false);
        final var abbreviated = new NpmFile.Metadata(name, true);
        final var tarball = new NpmFile.Tarball(name, "1.0.0");
        assertEquals(name + "/-/full", full.path());
        assertEquals(name + "/-/abbreviated", abbreviated.path());
        assertEquals(name + "/1.0.0", tarball.path());
        assertEquals(upstream, full.upstreamPath());
        assertEquals(upstream, abbreviated.upstreamPath());
        assertEquals(upstream + "/1.0.0", tarball.upstreamPath());
        assertEquals("https://npm.example.org/npm/" + name + "/-/" + unscoped + "-1.0.0.tgz",
                tarball.link(URI.create("https://npm.example.org/npm/")));
        assertEquals(abbreviated, tarball.abbreviated());
    }

    @Test
    void acceptSentUpstream() {
        assertEquals("application/json", new NpmFile.Metadata("a", false).accept());
        assertEquals(ABBREVIATED, new NpmFile.Metadata("a", true).accept());
    }

    @Test
    void tarballOfOneVersion() {
        assertEquals(Optional.of(new NpmFile.Tarball("a", "1.0.0")), NpmFile.Tarball.of("a", "1.0.0"));
        assertEquals(Optional.empty(), NpmFile.Tarball.of("a", "latest"));
    }

    @Test
    void refusesWhatTheGrammarDoesNotAllow() {
        assertThrows(IllegalArgumentException.class, () -> new NpmFile.Metadata("a/b", false));
        assertThrows(IllegalArgumentException.class, () -> new NpmFile.Tarball("a/b", "1.0.0"));
        assertThrows(IllegalArgumentException.class, () -> new NpmFile.Tarball("a", "1.0"));
    }
}
