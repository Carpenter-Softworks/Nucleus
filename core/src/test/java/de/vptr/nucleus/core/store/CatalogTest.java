package de.vptr.nucleus.core.store;

import static de.vptr.nucleus.core.store.DenyRulesTest.DENIED;
import static de.vptr.nucleus.core.store.DenyRulesTest.OTHER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Verification;

class CatalogTest {

    private static final DenyRules RULES = new DenyRules(Set.of(DENIED),
            Map.of("releases", Set.of("a/file", "a/dir", "b", "a/deep/er"), "snapshots", Set.of("a/open")));

    private final FakeIndex index = new FakeIndex();
    private final Catalog catalog = new Catalog(this.index, RULES);

    private static CatalogIndex.Child file(final String name, final Digest sha256) {
        return file(name, sha256, Optional.empty());
    }

    private static CatalogIndex.Child file(final String name, final Digest sha256, final Optional<Digest> embedded) {
        return new CatalogIndex.Child(name, 1, 3, Instant.EPOCH, Optional.of(new CatalogIndex.Entry(sha256,
                Verification.VERIFIED, Optional.of("text/plain"), Instant.EPOCH, embedded)));
    }

    private static CatalogIndex.Child directory(final String name) {
        return new CatalogIndex.Child(name, 2, 6, Instant.EPOCH, Optional.empty());
    }

    private List<Optional<String>> marks(final String prefix, final CatalogIndex.Child... children) throws IOException {
        this.index.level = new CatalogIndex.Children(List.of(children), false);
        final var listing = this.catalog.children("releases", "upstream", prefix, Optional.empty(), 10);
        assertEquals(List.of(children), listing.rows().stream().map(Catalog.Row::child).toList());
        return listing.rows().stream().map(Catalog.Row::deniedBy).toList();
    }

    @Test
    void pathRulesMarkTheNamesThatTheyCover() throws IOException {
        assertEquals(
                List.of(Optional.of("a/file"), Optional.of("a/dir"), Optional.empty(), Optional.empty(),
                        Optional.empty()),
                this.marks("a/", file("file", OTHER), directory("dir/"), directory("deep/"), file("open", OTHER),
                        directory("open/")));
    }

    @Test
    void parentRuleMarksFilesAndDirectories() throws IOException {
        assertEquals(List.of(Optional.of("b"), Optional.of("b")),
                this.marks("b/c/", file("file", OTHER), directory("dir/")));
        assertEquals(List.of(Optional.of("b")), this.marks("", directory("b/")));
    }

    @Test
    void digestRuleMarksFilesAndPathRulesComeFirst() throws IOException {
        assertEquals(List.of(Optional.of(DENIED.toString()), Optional.of("a/file")),
                this.marks("a/", file("other", DENIED), file("file", DENIED)));
    }

    @Test
    void digestRuleMarksFilesByWhatTheyEmbed() throws IOException {
        assertEquals(List.of(Optional.of(DENIED.toString())),
                this.marks("a/", file("other", OTHER, Optional.of(DENIED))));
    }

    private static CatalogIndex.Feed feed(final String name, final Optional<Digest> copy) {
        return new CatalogIndex.Feed(name + ".json.gz", name + ".meta", copy
                .map(sha256 -> new CatalogIndex.Stored(name + ".json.gz/2024-01-01T00:00:00Z", Instant.EPOCH, sha256)),
                Optional.of(new CatalogIndex.Stored(name + ".meta", Instant.EPOCH, OTHER)));
    }

    private Optional<String> mark(final CatalogIndex.Feed feed, final String... rules) throws IOException {
        this.index.feeds = List.of(feed);
        final var denies = new DenyRules(Set.of(DENIED), Map.of("nvd", Set.of(rules)));
        final var rows = new Catalog(this.index, denies).newestFeeds("nvd", "upstream");
        assertEquals(List.of(feed), rows.stream().map(Catalog.FeedRow::feed).toList());
        return rows.getFirst().deniedBy();
    }

    @Test
    void pathRulesMarkFeedsByTheirNameCopyOrMeta() throws IOException {
        final var feed = feed("a", Optional.of(OTHER));
        for (final var rule : List.of("a.json.gz", "a.json.gz/2024-01-01T00:00:00Z", "a.meta")) {
            assertEquals(Optional.of(rule), this.mark(feed, rule));
        }
        assertEquals(Optional.empty(), this.mark(feed, "a.json.gz/2023-01-01T00:00:00Z", "b.meta"));
    }

    @Test
    void digestRuleMarksFeedsByTheirCopyAndPathRulesComeFirst() throws IOException {
        final var feed = feed("a", Optional.of(DENIED));
        assertEquals(Optional.of(DENIED.toString()), this.mark(feed));
        assertEquals(Optional.of("a.json.gz"), this.mark(feed, "a.json.gz"));
        assertEquals(Optional.of("a.meta"), this.mark(feed, "a.meta"));
    }

    /** nucleus reads the {@code .meta} before a feed, so denying it refuses the feed. */
    @Test
    void digestRuleMarksFeedsByTheirMeta() throws IOException {
        final var meta = Optional.of(new CatalogIndex.Stored("a.meta", Instant.EPOCH, DENIED));
        assertEquals(Optional.of(DENIED.toString()),
                this.mark(new CatalogIndex.Feed("a.json.gz", "a.meta", Optional.empty(), meta)));
        assertEquals(Optional.of(DENIED.toString()),
                this.mark(new CatalogIndex.Feed("a.json.gz", "a.meta", feed("a", Optional.of(OTHER)).newest(), meta)));
    }

    @Test
    void feedWithoutCopyIsMarkedByItsName() throws IOException {
        final var feed = feed("a", Optional.empty());
        assertEquals(Optional.of("a.json.gz"), this.mark(feed, "a.json.gz"));
        assertEquals(Optional.empty(), this.mark(feed));
    }

    @Test
    void feedRuleOfAnotherRepositoryDoesNotApply() throws IOException {
        this.index.feeds = List.of(feed("a", Optional.of(OTHER)));
        final var denies = new DenyRules(Set.of(), Map.of("releases", Set.of("a.json.gz", "a.meta")));
        assertEquals(Optional.empty(),
                new Catalog(this.index, denies).newestFeeds("nvd", "upstream").getFirst().deniedBy());
    }

    @Test
    void childrenGoToTheIndexAsAskedAndSayWhetherMoreFollow() throws IOException {
        this.index.level = new CatalogIndex.Children(List.of(), true);
        final var listing = this.catalog.children("releases", "upstream", "a/", Optional.of("x"), 7);
        assertEquals(new Catalog.Listing(List.of(), true), listing);
        assertEquals(List.of("releases", "upstream", "a/", Optional.of("x"), 7), this.index.arguments);
    }

    @Test
    void totalsAndFeedsArePassedThrough() throws IOException {
        assertEquals(42, this.catalog.stored());
        final var upstreams = Map.of("releases", "upstream");
        assertSame(this.index.holdings, this.catalog.holdings(upstreams));
        assertEquals(List.of(upstreams), this.index.arguments);
        this.index.arguments.clear();
        assertEquals(List.of(), this.catalog.newestFeeds("nvd", "upstream"));
        assertEquals(List.of("nvd", "upstream"), this.index.arguments);
    }

    @Test
    void listsAreCopied() {
        final var children = new ArrayList<>(List.of(directory("a/")));
        final var rows = new ArrayList<>(List.of(new Catalog.Row(directory("a/"), Optional.empty())));
        final var level = new CatalogIndex.Children(children, false);
        final var listing = new Catalog.Listing(rows, false);
        children.clear();
        rows.clear();
        assertEquals(1, level.children().size());
        assertEquals(1, listing.rows().size());
    }

    /** Gives what the test sets, and keeps the arguments of the calls. */
    private static final class FakeIndex implements CatalogIndex {

        private final List<Object> arguments = new ArrayList<>();
        private final List<Holding> holdings = List.of(new Holding("releases", 2, 6, Instant.EPOCH, 1));
        private List<Feed> feeds = List.of();
        private Children level = new Children(List.of(), false);

        @Override
        public long stored() {
            return 42;
        }

        @Override
        public List<Holding> holdings(final Map<String, String> currentUpstreams) {
            this.arguments.add(currentUpstreams);
            return this.holdings;
        }

        @Override
        public Children children(final String repository, final String upstream, final String prefix,
                final Optional<String> after, final int limit) {
            this.arguments.addAll(List.of(repository, upstream, prefix, after, limit));
            return this.level;
        }

        @Override
        public List<Feed> newestFeeds(final String repository, final String upstream) {
            this.arguments.addAll(List.of(repository, upstream));
            return this.feeds;
        }
    }
}
