package de.vptr.nucleus.core.pypi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PypiFileTest {

    private static final String JSON = "application/vnd.pypi.simple.v1+json";
    private static final String PIP = JSON + ", application/vnd.pypi.simple.v1+html; q=0.1, text/html; q=0.01";

    @ParameterizedTest
    @CsvSource({ "requests, requests", "requests/, requests", "Requests/, requests", "REQUESTS, requests", "a, a",
            "1/, 1", "zope.interface/, zope-interface", "zope_interface, zope-interface",
            "zope-interface/, zope-interface", "Zope.Interface, zope-interface",
            "Typing__Extensions, typing-extensions", "typing._-extensions/, typing-extensions",
            "a.b_c-D--e..f, a-b-c-d-e-f" })
    void page(final String path, final String project) {
        assertEquals(Optional.of(new PypiFile.Page(project, false)), PypiFile.of(path, ""));
    }

    @ParameterizedTest
    @CsvSource({ "requests/requests-2.32.3-py3-none-any.whl, requests, requests-2.32.3-py3-none-any.whl",
            "Zope._Interface/Zope.Interface-1.0.TAR.GZ, zope-interface, Zope.Interface-1.0.TAR.GZ",
            "a/a-1.0+local.1.tar.gz, a, a-1.0+local.1.tar.gz", "a/a-1!2.0.tar.gz, a, a-1!2.0.tar.gz",
            "a/1.0.zip, a, 1.0.zip", "a/_a-1.0.tar.gz, a, _a-1.0.tar.gz", "a/a, a, a", "a/metadata, a, metadata",
            "a/a.metadata.zip, a, a.metadata.zip" })
    void distributionAndMetadata(final String path, final String project, final String filename) {
        assertEquals(Optional.of(new PypiFile.Distribution(project, filename)), PypiFile.of(path, PIP));
        assertEquals(Optional.of(new PypiFile.Metadata(project, filename)), PypiFile.of(path + ".metadata", PIP));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "/", "-", "-a/", "a-/", ".a", "a.", "_a", "a_/", "a~b", "a+b", "a!", "/a", "a//",
            "a/b/c", "a/b/", "a/-", "a/-/json", "a/.b", "a/-b.whl", "a/b~c", "a/b c", "a/b%20c", "a/b,c", "a/b@c",
            "a/b.whl/metadata", "a/b.whl/x.metadata", "-a/b.whl", "a-/b.whl", "a/.metadata", "a/-b.metadata",
            "a/.b.metadata", "a/b~c.metadata", "a/b.metadata.metadata" })
    void none(final String path) {
        assertEquals(Optional.empty(), PypiFile.of(path, JSON));
    }

    @ParameterizedTest
    @ValueSource(strings = { JSON, PIP, "APPLICATION/VND.PYPI.SIMPLE.V1+JSON", JSON + "; q=0", "text/html," + JSON })
    void jsonIfAccepted(final String accept) {
        assertEquals(Optional.of(new PypiFile.Page("a", true)), PypiFile.of("a", accept));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "*/*", "text/html", "application/json", "application/vnd.pypi.simple.v1+html",
            "application/vnd.pypi.simple.v2+json" })
    void htmlOtherwise(final String accept) {
        assertEquals(Optional.of(new PypiFile.Page("a", false)), PypiFile.of("a", accept));
    }

    @Test
    void pages() {
        final var json = new PypiFile.Page("zope-interface", true);
        final var html = new PypiFile.Page("zope-interface", false);
        assertEquals("zope-interface/-/json", json.path());
        assertEquals("zope-interface/-/html", html.path());
        assertEquals("zope-interface/", json.upstreamPath());
        assertEquals("zope-interface/", html.upstreamPath());
        assertEquals(JSON, json.contentType());
        assertEquals("text/html; charset=utf-8", html.contentType());
        assertEquals(JSON, PypiFile.JSON_TYPE);
    }

    @Test
    void files() {
        final var publicUrl = URI.create("https://pypi.example.org/simple/");
        final var distribution = new PypiFile.Distribution("a-b", "A_b-1!1.0+x.tar.gz");
        final var metadata = new PypiFile.Metadata("a-b", "A_b-1!1.0+x.tar.gz");
        assertEquals("a-b/A_b-1!1.0+x.tar.gz", distribution.path());
        assertEquals("a-b/A_b-1!1.0+x.tar.gz/metadata", metadata.path());
        assertEquals("a-b/", distribution.upstreamPath());
        assertEquals("a-b/", metadata.upstreamPath());
        assertEquals("https://pypi.example.org/simple/a-b/A_b-1!1.0+x.tar.gz", distribution.link(publicUrl));
        assertEquals("https://pypi.example.org/simple/a-b/A_b-1!1.0+x.tar.gz", metadata.link(publicUrl));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "A", "a.b", "a_b", "a--b", "-a", "a-", "a/b" })
    void refusesProjectsThatAreNotNormalised(final String project) {
        assertThrows(IllegalArgumentException.class, () -> new PypiFile.Page(project, true));
        assertThrows(IllegalArgumentException.class, () -> new PypiFile.Distribution(project, "a.whl"));
        assertThrows(IllegalArgumentException.class, () -> new PypiFile.Metadata(project, "a.whl"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "-a", ".a", "..", "a/b", "../a", "a b", "a%2e", "a?b", "a#b", "a\n", "a.metadata" })
    void refusesFileNamesOutsideTheGrammar(final String filename) {
        assertThrows(IllegalArgumentException.class, () -> new PypiFile.Distribution("a", filename));
        assertThrows(IllegalArgumentException.class, () -> new PypiFile.Metadata("a", filename));
    }
}
