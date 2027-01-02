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
    private static final String FIRST_SPELLING = PUBLIC_URL + "demo/" + FILENAME;

    private static String link(final Optional<String> base, final String filename, final Optional<String> url) {
        final var entry = new FileEntry(filename, url, new LinkedHashSet<>(), new LinkedHashSet<>(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty());
        return new FileLinks(PUBLIC_URL, base.map(URI::create), PAGE, "demo").link(entry);
    }

    @ParameterizedTest
    @ValueSource(strings = { BASE + "ab/cd/" + FILENAME, "../../packages/ab/cd/" + FILENAME })
    void linksInTheFirstSpellingWithoutThePlaceOfFiles(final String url) {
        assertEquals(FIRST_SPELLING, link(Optional.empty(), FILENAME, Optional.of(url)));
    }

    @ParameterizedTest
    @CsvSource({ BASE + "ab/cd/demo-1.0.tar.gz, ab/cd/demo-1.0.tar.gz", BASE + "demo-1.0.tar.gz, demo-1.0.tar.gz",
            "../../packages/ab/demo-1.0.tar.gz, ab/demo-1.0.tar.gz", "/packages/ab/demo-1.0.tar.gz, ab/demo-1.0.tar.gz",
            BASE + "ab/demo-1.0.tar.gz#sha256=00, ab/demo-1.0.tar.gz" })
    void linksTheFileBelowThePlaceOfFiles(final String url, final String path) {
        assertEquals(PUBLIC_URL + "-/files/" + path, link(Optional.of(BASE), FILENAME, Optional.of(url)));
    }

    /** The link holds the upstream's text, as uv writes it into its lockfile. */
    @ParameterizedTest
    @CsvSource({ "ab/demo-1.0%2Blocal.tar.gz, demo-1.0+local.tar.gz", "a~b/demo-1.0.tar.gz, demo-1.0.tar.gz",
            "@ab/demo-1.0.tar.gz, demo-1.0.tar.gz", "@ab%2Fdemo-1.0.tar.gz, demo-1.0.tar.gz",
            "a=b/demo-1.0.tar.gz, demo-1.0.tar.gz", ".ab/demo-1.0.tar.gz, demo-1.0.tar.gz" })
    void linksTheUpstreamsTextUnchanged(final String path, final String filename) {
        assertEquals(PUBLIC_URL + "-/files/" + path, link(Optional.of(BASE), filename, Optional.of(BASE + path)));
    }

    /** A request path has at most 1000 characters, that of the metadata and the path of {@code publicUrl} included. */
    @ParameterizedTest
    @CsvSource({ "0, true", "1, false", "9, false", "10, false" })
    void linksOnlyPathThatIsNotTooLongForTheRequest(final int excess, final boolean proxied) {
        final var rest = "/" + FILENAME;
        final var fixed = PUBLIC_URL.getRawPath() + "-/files/" + rest + ".metadata";
        final var path = "a".repeat(1000 - fixed.length() + excess) + rest;

        assertEquals(proxied ? PUBLIC_URL + "-/files/" + path : FIRST_SPELLING,
                link(Optional.of(BASE), FILENAME, Optional.of(BASE + path)));
    }

    /** Outside the place, not a path of the second spelling, or one that asks for something else. */
    @ParameterizedTest
    @ValueSource(strings = { "https://elsewhere.example.org/packages/demo-1.0.tar.gz",
            "https://files.example.org/other/demo-1.0.tar.gz", "https://files.example.org/packages", BASE,
            "demo-1.0.tar.gz", BASE + "ab/demo-1.0.tar.gz?a=b", BASE + "a%2Fb/demo-1.0.tar.gz",
            BASE + "ab/../demo-1.0.tar.gz", BASE + "./demo-1.0.tar.gz", BASE + "ab//demo-1.0.tar.gz",
            BASE + "ab/demo-2.0.tar.gz", BASE + "ab/demo-1.0.tar.gz.metadata", "https://secret %" })
    void linksInTheFirstSpellingWhatTheSecondCannotName(final String url) {
        assertEquals(FIRST_SPELLING, link(Optional.of(BASE), FILENAME, Optional.of(url)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "other-1.0.tar.gz", "demo.tar.gz" })
    void linksInTheFirstSpellingWhereTheNameDoesNotGiveTheProject(final String filename) {
        assertEquals(PUBLIC_URL + "demo/" + filename,
                link(Optional.of(BASE), filename, Optional.of(BASE + "ab/" + filename)));
    }

    @Test
    void linksInTheFirstSpellingAnEntryWithoutLink() {
        assertEquals(FIRST_SPELLING, link(Optional.of(BASE), FILENAME, Optional.empty()));
    }
}
