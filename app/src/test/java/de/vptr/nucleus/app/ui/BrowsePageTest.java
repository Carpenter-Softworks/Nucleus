package de.vptr.nucleus.app.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.store.Catalog;
import de.vptr.nucleus.core.store.CatalogIndex.Child;
import de.vptr.nucleus.core.store.CatalogIndex.Children;
import de.vptr.nucleus.core.store.CatalogIndex.Entry;
import de.vptr.nucleus.core.store.DenyRules;

class BrowsePageTest {

    private static final Instant FETCHED = Instant.parse("2026-12-27T04:26:07Z");
    private static final Instant USED = Instant.parse("2026-12-27T05:00:00Z");
    private static final String TIME = "2026-12-27 04:26:07 UTC";
    private static final Map<String, String> UPSTREAMS = Map.of("npm", "identity");

    @Test
    void showsFilesAndDirectories() throws IOException {
        final var index = index(false, directory("sub/"), directory("bad/"),
                file("a.tgz", 'a', Verification.VERIFIED, Optional.of("text/plain")),
                file("b.tgz", 'b', Verification.CORRUPTION_CHECKED, Optional.empty()),
                file("c.tgz", 'c', Verification.UNVERIFIED, Optional.empty()));
        final var page = BrowsePage
                .of(new Catalog(index, new DenyRules(Set.of(FixedIndex.sha256('c')), Map.of("npm", Set.of("p/bad")))),
                        UPSTREAMS, "/browse/npm/p/", Optional.empty())
                .orElseThrow();

        final var used = "2026-12-27 05:00:00 UTC";
        assertEquals("npm", page.repository());
        assertEquals("p/", page.prefix());
        assertEquals(List.of(new BrowsePage.Row("sub/", "/browse/npm/p/sub/", "2", "1.5 KiB", TIME, "", "", "", "", ""),
                new BrowsePage.Row("bad/", "/browse/npm/p/bad/", "2", "1.5 KiB", TIME, "", "", "", "",
                        "denied by p/bad"),
                new BrowsePage.Row("a.tgz", "", "1", "5 bytes", TIME, "verified", "text/plain",
                        "sha256:" + "a".repeat(64), used, ""),
                new BrowsePage.Row("b.tgz", "", "1", "5 bytes", TIME, "checked for corruption", "",
                        "sha256:" + "b".repeat(64), used, ""),
                new BrowsePage.Row("c.tgz", "", "1", "5 bytes", TIME, "not verified", "", "sha256:" + "c".repeat(64),
                        used, "denied by sha256:" + "c".repeat(64))),
                page.rows());
        assertEquals("", page.next());
        assertEquals("", page.start());
        assertEquals(List.of("npm identity p/ Optional.empty 100"), index.asked());
    }

    @ParameterizedTest
    @CsvSource({ "/browse/npm/, /cache", "/browse/npm/a/, /browse/npm/", "/browse/npm/a/b/, /browse/npm/a/",
            "/browse/npm/@s/p/, /browse/npm/@s/" })
    void linksTheLevelAbove(final String path, final String above) throws IOException {
        assertEquals(above, of(path, Optional.empty(), false, directory("x/")).orElseThrow().up());
    }

    /** Each needs an escape in a link, which would name another path, or none. */
    @ParameterizedTest
    @ValueSource(strings = { "a b/", "a%2f/", "a%41/", "a?/", "a#/", "a<b/", "a\"/", "a;b/", "./", "../", "/" })
    void linksNoNameThatNeedsAnEscape(final String name) throws IOException {
        assertEquals("",
                of("/browse/npm/", Optional.empty(), false, directory(name)).orElseThrow().rows().getFirst().link());
    }

    @Test
    void linksNoPathThatIsTooLong() throws IOException {
        final var longest = "a".repeat(1000 - "/browse/npm//".length()) + "/";
        assertEquals("/browse/npm/" + longest,
                of("/browse/npm/", Optional.empty(), false, directory(longest)).orElseThrow().rows().getFirst().link());
        assertEquals("", of("/browse/npm/", Optional.empty(), false, directory("a" + longest)).orElseThrow().rows()
                .getFirst().link());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = { "a&b | a%26b", "a+b | a%2Bb", "a%b | a%25b", "a b | a%20b", "a/ | a%2F", "a=b#c | a%3Db%23c" })
    void linksTheNextPageByTheLastName(final String name, final String encoded) throws IOException {
        final var page =
                of("/browse/npm/p/", Optional.empty(), true, directory("first/"), directory(name)).orElseThrow();
        assertEquals("/browse/npm/p/?after=" + encoded, page.next());
        assertEquals("", page.start());
    }

    @Test
    void linksTheStartAfterCursor() throws IOException {
        final var page = of("/browse/npm/p/", Optional.of("a"), false, directory("b/")).orElseThrow();
        assertEquals("/browse/npm/p/", page.start());
        assertEquals("", page.next());
    }

    /** No slash after the repository, no final slash, or a repository that is not served. */
    @ParameterizedTest
    @ValueSource(strings = { "/browse/", "/browse/npm", "/browse/npm/a", "/browse/images/", "/browse/nothing/a/" })
    void namesNoListing(final String path) throws IOException {
        assertEquals(Optional.empty(), of(path, Optional.empty(), false, directory("x/")));
    }

    @Test
    void namesNoListingWithoutContent() throws IOException {
        assertEquals(Optional.empty(), of("/browse/npm/", Optional.empty(), false));
        assertEquals(Optional.empty(), of("/browse/npm/", Optional.of("z"), false));
    }

    private static Optional<BrowsePage> of(final String path, final Optional<String> after, final boolean more,
            final Child... children) throws IOException {
        return BrowsePage.of(new Catalog(index(more, children), new DenyRules(Set.of(), Map.of())), UPSTREAMS, path,
                after);
    }

    private static FixedIndex index(final boolean more, final Child... children) {
        return new FixedIndex(0, List.of(), new Children(List.of(children), more), Map.of());
    }

    private static Child directory(final String name) {
        return new Child(name, 2, 1536, FETCHED, Optional.empty());
    }

    private static Child file(final String name, final char digit, final Verification verification,
            final Optional<String> contentType) {
        return new Child(name, 1, 5, FETCHED,
                Optional.of(new Entry(FixedIndex.sha256(digit), verification, contentType, USED, Optional.empty())));
    }
}
