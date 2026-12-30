package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.pypi.Pages.KEPT;
import static de.vptr.nucleus.core.pypi.Pages.page;
import static de.vptr.nucleus.core.pypi.Pages.stream;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.RefusedContentException;

class ProjectPageTest {

    static Stream<Arguments> leftOut() {
        return Pages.leftOut();
    }

    static List<String> noListOfFiles() {
        return Pages.noListOfFiles();
    }

    @Test
    void findsFileOfTheFixture() throws IOException {
        final var file = ProjectPage
                .find(new ByteArrayInputStream(Pages.fixture("demo.json")), "demo-1.0-py3-none-any.whl").orElseThrow();
        assertEquals(Optional.of("https://files.example.org/packages/aa/bb/demo-1.0-py3-none-any.whl"), file.url());
        assertEquals("sha256:" + "2b".repeat(32), file.digests().getLast().toString());
        assertEquals("sha256:" + "1a".repeat(32), file.metadataDigests().getLast().toString());
    }

    @Test
    void findsTheLastOfEqualNames() throws IOException {
        final var page = page("{\"filename\":\"a\",\"url\":\"1\"}", "{\"filename\":\"a\",\"url\":\"2\"}",
                "{\"filename\":\"b\",\"url\":\"3\"}");
        assertEquals(Optional.of("2"), ProjectPage.find(stream(page), "a").flatMap(FileEntry::url));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{}", "{\"files\":[]}", "{\"files\":[{\"filename\":\"A\"}]}",
            "{\"other\":{\"files\":[{\"filename\":\"a\"}]}}", "{\"files\":[{\"x\":{\"filename\":\"a\"}}]}",
            "{\"files\":[{\"filename\":\"a\"}],\"files\":[{\"filename\":\"b\"}]}" })
    void findsNoFileThatThePageDoesNotList(final String page) throws IOException {
        assertEquals(Optional.empty(), ProjectPage.find(stream(page), "a"));
    }

    @ParameterizedTest
    @MethodSource("leftOut")
    void leavesOutEntryWithoutFileName(final String page, final int kept) throws IOException {
        assertEquals(kept, names(page).size());
        for (final var name : List.of("a.whl", "a-py27,py36.whl", "a,b.whl", "a.whl.metadata", "1")) {
            assertEquals(Optional.empty(), ProjectPage.find(stream(page), name));
        }
        assertEquals(kept > 0, ProjectPage.find(stream(page), "kept-1.0.tar.gz").isPresent());
    }

    @Test
    void takesAnEntryByItsLastFileName() throws IOException {
        final var page = page("{\"filename\":\"a,b\",\"filename\":\"a\"}");
        assertEquals(List.of("a"), names(page));
    }

    @Test
    void passesOnTheEntriesOfTheLastFilesInItsOrder() throws IOException {
        assertEquals(List.of("c", "a"), names(
                "{\"files\":[{\"filename\":\"b\"}],\"a\":1,\"files\":[{\"filename\":\"c\"},{\"filename\":\"a\"}]}"));
    }

    @Test
    void readsTheStatusOfTheProject() throws IOException {
        final var listing = listing("{\"files\":[],\"project-status\":{\"x\":[1],\"reason\":\"r\",\"status\":\"s\"}}");
        assertEquals(Optional.of("s"), listing.status());
        assertEquals(Optional.of("r"), listing.reason());
    }

    @ParameterizedTest
    @ValueSource(strings = { "1", "null", "\"a\"", "[{\"status\":\"a\"}]", "{}", "{\"status\":1,\"reason\":{}}",
            "{\"status\":\"a\",\"status\":[],\"reason\":\"a\",\"reason\":null}" })
    void takesNoStatusBesidesStringsOfTheLastObject(final String later) throws IOException {
        final var listing =
                listing("{\"project-status\":{\"status\":\"s\",\"reason\":\"r\"},\"project-status\":" + later + "}");
        assertEquals(Optional.empty(), listing.status());
        assertEquals(Optional.empty(), listing.reason());
    }

    @ParameterizedTest
    @MethodSource("noListOfFiles")
    void refusesFilesThatListNoEntries(final String page) {
        final var failure = assertThrows(RefusedContentException.class, () -> ProjectPage.find(stream(page), "a"));
        assertEquals("The page does not list its files as objects", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "[]", "\"a\"", "{", "{\"files\":[{\"filename\":\"a\"}", "{\"files\":[{}",
            "{\"files\":[{}]}{}", "{\"files\":[{\"filename\":\"a\"}]} x", "{\"project-status\":{\"status\":\"a\"" })
    void returnsNothingOfPageThatIsNotOneObject(final String page) {
        assertThrows(RefusedContentException.class, () -> ProjectPage.find(stream(page), "a"));
    }

    @Test
    void closesThePage() throws IOException {
        final var closed = new AtomicInteger();
        final var page = new ByteArrayInputStream(page(KEPT).getBytes(UTF_8)) {
            @Override
            public void close() {
                closed.incrementAndGet();
            }
        };
        ProjectPage.find(page, "a");
        assertEquals(1, closed.get());
    }

    private static List<String> names(final String page) throws IOException {
        return ProjectPage.<List<String>>read(stream(page), ArrayList::new, (names, file) -> names.add(file.filename()))
                .files();
    }

    private static ProjectPage.Listing<List<String>> listing(final String page) throws IOException {
        return ProjectPage.read(stream(page), ArrayList::new, (names, file) -> names.add(file.filename()));
    }
}
