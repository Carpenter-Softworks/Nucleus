package de.vptr.nucleus.core.p2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.p2.P2File.Artifact;
import de.vptr.nucleus.core.p2.P2File.Artifact.Kind;
import de.vptr.nucleus.core.p2.P2File.Index;
import de.vptr.nucleus.core.p2.P2File.Metadata;
import de.vptr.nucleus.core.p2.P2File.Metadata.Name;

class P2FileTest {

    private static final String NESTED = "releases/2026-12/202612091000/";

    @ParameterizedTest
    @ValueSource(strings = { "", "a/", NESTED, "plugins/", "features/binary/", "a b/.../-a/a-/", "p2.index/" })
    void index(final String directory) {
        final var path = directory + "p2.index";
        final var index = new Index(directory);
        assertEquals(Optional.of(index), P2File.of(path));
        assertEquals(path, index.path());
        assertEquals(directory, index.directory());
    }

    @ParameterizedTest
    @CsvSource({ "content, CONTENT", "artifacts, ARTIFACTS", "compositeContent, COMPOSITE_CONTENT",
            "compositeArtifacts, COMPOSITE_ARTIFACTS" })
    void document(final String text, final Name name) {
        assertEquals(text, name.text());
        for (final var directory : List.of("", NESTED, "plugins/", "binary/", "content.jar/")) {
            final var metadata = new Metadata(directory, name);
            assertEquals(Optional.of(metadata), P2File.of(directory + text + ".jar"));
            assertEquals(directory + text + ".jar", metadata.path());
            assertEquals(directory, metadata.directory());
            assertEquals(text + ".xml", metadata.entry());
            assertEquals(directory + text + ".xml", metadata.xmlPath());
        }
    }

    @ParameterizedTest
    @CsvSource({ "PLUGIN, plugins, osgi.bundle, .jar", "FEATURE, features, org.eclipse.update.feature, .jar",
            "BINARY, binary, binary, ''" })
    void artifact(final Kind kind, final String segment, final String classifier, final String ending) {
        assertEquals(segment, kind.segment());
        assertEquals(classifier, kind.classifier());
        assertEquals(ending, kind.ending());
        final var id = "org.eclipse.swt.gtk.linux.x86_64";
        final var version = "3.130.0.v20261013-1532";
        final var file = segment + "/" + id + "_" + version + ending;
        final var canonical = segment + "/" + id + "/" + version;

        final var atRoot = new Artifact(kind, id, version, "");
        assertEquals(Optional.of(atRoot), P2File.of(file));
        assertEquals(canonical, atRoot.path());
        assertEquals(file, atRoot.upstreamPath());
        assertEquals(classifier, atRoot.classifier());
        assertEquals(new Metadata("", Name.ARTIFACTS), atRoot.listing());

        final var nested = new Artifact(kind, id, version, NESTED);
        assertEquals(Optional.of(nested), P2File.of(NESTED + file));
        assertEquals(canonical + "/-/releases/2026-12/202612091000", nested.path());
        assertEquals(NESTED + file, nested.upstreamPath());
        assertEquals(NESTED, nested.directory());
        assertEquals(new Metadata(NESTED, Name.ARTIFACTS), nested.listing());
    }

    @ParameterizedTest
    @CsvSource({ "plugins/a_1.0.0.jar, a, 1.0.0", "plugins/A-b.c_10.20.30.jar, A-b.c, 10.20.30",
            "plugins/_1.0.0.jar_1.0.0.jar, _1.0.0.jar, 1.0.0", "plugins/a_b_1.0.0.jar, a_b, 1.0.0",
            "plugins/a_1.0.0.b_2.jar, a, 1.0.0.b_2", "plugins/a_b_1.0.0.c_d.jar, a_b, 1.0.0.c_d",
            "plugins/a_1.0.0_2.0.0.jar, a_1.0.0, 2.0.0", "plugins/a__1.0.0._.jar, a_, 1.0.0._",
            "plugins/a_1.0.0.-.jar, a, 1.0.0.-", "plugins/content_1.0.0.jar, content, 1.0.0" })
    void splitOfIdAndVersion(final String path, final String id, final String version) {
        assertEquals(Optional.of(new Artifact(Kind.PLUGIN, id, version, "")), P2File.of(path));
    }

    @Test
    void kindIsTheSegmentBeforeTheFile() {
        assertEquals(Optional.of(new Artifact(Kind.PLUGIN, "a", "1.0.0", "plugins/")),
                P2File.of("plugins/plugins/a_1.0.0.jar"));
        assertEquals(Optional.of(new Artifact(Kind.BINARY, "a", "1.0.0", "features/")),
                P2File.of("features/binary/a_1.0.0"));
        // A qualifier may spell what is an ending elsewhere.
        assertEquals(Optional.of(new Artifact(Kind.BINARY, "a", "1.0.0.jar", "")), P2File.of("binary/a_1.0.0.jar"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "/", "p2.index/", "content.jar/", "plugins/a_1.0.0.jar/", "/p2.index", "a//p2.index",
            "//content.jar", "a//plugins/a_1.0.0.jar", "-/p2.index", "a/-/content.jar", "-/plugins/a_1.0.0.jar",
            "plugins/-/a_1.0.0.jar", "-/check-proxy", "-/check-trust", "content.xml", "content.xml.xz", "artifacts.xml",
            "artifacts.xml.xz", "compositeContent.xml", "site.xml", "site.jar", "Content.jar", "content.JAR",
            "xcontent.jar", "p2.inf", "a.p2.index", "content", "a_1.0.0.jar", "plugin/a_1.0.0.jar",
            "xplugins/a_1.0.0.jar", "a/xbinary/a_1.0.0", "Plugins/a_1.0.0.jar", "plugins/a/a_1.0.0.jar", "plugins",
            "plugins/", "plugins/a_1.0.0", "plugins/a_1.0.0.zip", "plugins/a_1.0.0.jar.pack.gz", "features/a_1.0.0",
            "binary/a_1.0.0.tar.gz", "plugins/a.jar", "plugins/a_.jar", "plugins/_1.0.0.jar", "plugins/.a_1.0.0.jar",
            "plugins/-a_1.0.0.jar", "plugins/a b_1.0.0.jar", "plugins/a~_1.0.0.jar", "plugins/a-1.0.0.jar",
            "plugins/a_1.0.jar", "plugins/a_1.0.0..jar", "plugins/a_1.0.0.a.b.jar", "plugins/a_1.0.0.0.0.jar",
            "plugins/a_1.0.0-rc.jar", "plugins/a_v1.0.0.jar", "plugins/a_1..0.jar", "plugins/a_1.0.0.a+b.jar" })
    void namesNoFile(final String path) {
        assertEquals(Optional.empty(), P2File.of(path));
    }

    @Test
    void differentRequestsHaveDifferentCanonicalPaths() {
        final var requests = List.of("p2.index", "a/p2.index", "plugins/p2.index", "content.jar", "artifacts.jar",
                "compositeContent.jar", "compositeArtifacts.jar", "a/content.jar", "plugins/content.jar",
                "plugins/a_1.0.0.jar", "features/a_1.0.0.jar", "binary/a_1.0.0", "binary/a_1.0.0.jar",
                "a/plugins/a_1.0.0.jar", "b/plugins/a_1.0.0.jar", "a/b/plugins/a_1.0.0.jar",
                "plugins/plugins/a_1.0.0.jar", "a/features/a_1.0.0.jar", "a/binary/a_1.0.0", "plugins/a_b_1.0.0.jar",
                "plugins/a_1.0.0.b.jar", "plugins/a_1.0.0_1.0.0.jar", "1.0.0/plugins/a_1.0.0.jar",
                "binary/content.jar_1.0.0");
        final var canonical =
                requests.stream().map(request -> P2File.of(request).orElseThrow().path()).collect(Collectors.toSet());
        assertEquals(requests.size(), canonical.size());
    }

    @Test
    void longPaths() {
        final var deep = "a/".repeat(495);
        assertEquals(Optional.of(new Index(deep)), P2File.of(deep + "p2.index"));
        assertEquals(Optional.empty(), P2File.of("plugins/a" + "_1.0.0.".repeat(140) + "!.jar"));
        assertEquals(Optional.empty(), P2File.of("plugins/a_1.0.0." + "_".repeat(970) + "!.jar"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "a", "/", "/a/", "a//", "-/", "a/-/b/" })
    void refusesDirectoriesOutsideTheGrammar(final String directory) {
        assertThrows(IllegalArgumentException.class, () -> new Index(directory));
        assertThrows(IllegalArgumentException.class, () -> new Metadata(directory, Name.CONTENT));
        assertThrows(IllegalArgumentException.class, () -> new Artifact(Kind.PLUGIN, "a", "1.0.0", directory));
    }

    @Test
    void refusesAnArtifactOutsideTheGrammar() {
        assertThrows(IllegalArgumentException.class, () -> new Artifact(Kind.PLUGIN, "a/b", "1.0.0", ""));
        assertThrows(IllegalArgumentException.class, () -> new Artifact(Kind.PLUGIN, "-", "1.0.0", ""));
        assertThrows(IllegalArgumentException.class, () -> new Artifact(Kind.PLUGIN, "a", "1.0", ""));
    }
}
