package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.pypi.Pages.PUBLIC_URL;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FileLinksTest {

    private static final String BASE = "https://files.example.org/packages/";
    private static final URI PAGE = URI.create("https://files.example.org/simple/demo/");
    private static final String FILENAME = "demo-1.0.tar.gz";
    private static final String TODAY = PUBLIC_URL + "demo/" + FILENAME;

    private static String link(final Optional<String> base, final String filename, final Optional<String> url) {
        final var entry = new FileEntry(filename, url, new LinkedHashSet<>(), new LinkedHashSet<>(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty());
        return new FileLinks(PUBLIC_URL, base.map(URI::create), PAGE, "demo").link(entry);
    }

    @ParameterizedTest
    @ValueSource(strings = { BASE + "ab/cd/" + FILENAME, "../../packages/ab/cd/" + FILENAME })
    void keepsTheLinkWithoutThePlaceOfFiles(final String url) {
        assertEquals(TODAY, link(Optional.empty(), FILENAME, Optional.of(url)));
    }

    @ParameterizedTest
    @CsvSource({ BASE + "ab/cd/demo-1.0.tar.gz, ab/cd/demo-1.0.tar.gz", BASE + "demo-1.0.tar.gz, demo-1.0.tar.gz",
            "../../packages/ab/demo-1.0.tar.gz, ab/demo-1.0.tar.gz", "/packages/ab/demo-1.0.tar.gz, ab/demo-1.0.tar.gz",
            BASE + "ab/demo-1.0.tar.gz#sha256=00, ab/demo-1.0.tar.gz" })
    void linksTheFileBelowThePlaceOfFiles(final String url, final String path) {
        assertEquals(PUBLIC_URL + "-/files/" + path, link(Optional.of(BASE), FILENAME, Optional.of(url)));
    }

    /** Outside the place, not a path of the second spelling, or one that asks for something else. */
    @ParameterizedTest
    @ValueSource(strings = { "https://elsewhere.example.org/packages/demo-1.0.tar.gz",
            "https://files.example.org/other/demo-1.0.tar.gz", "https://files.example.org/packages", BASE,
            "demo-1.0.tar.gz", BASE + "ab/demo-1.0.tar.gz?a=b", BASE + "a%2Fb/demo-1.0.tar.gz",
            BASE + "ab/../demo-1.0.tar.gz", BASE + "./demo-1.0.tar.gz", BASE + "ab//demo-1.0.tar.gz",
            BASE + "ab/demo-2.0.tar.gz", BASE + "ab/demo-1.0.tar.gz.metadata", "https://secret %" })
    void keepsLinkThatTheSecondSpellingCannotName(final String url) {
        assertEquals(TODAY, link(Optional.of(BASE), FILENAME, Optional.of(url)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "other-1.0.tar.gz", "demo.tar.gz" })
    void keepsLinkWhereTheNameGivesNotTheProject(final String filename) {
        assertEquals(PUBLIC_URL + "demo/" + filename,
                link(Optional.of(BASE), filename, Optional.of(BASE + "ab/" + filename)));
    }

    @Test
    void keepsTheLinkOfAnEntryWithoutOne() {
        assertEquals(TODAY, link(Optional.of(BASE), FILENAME, Optional.empty()));
    }
}
