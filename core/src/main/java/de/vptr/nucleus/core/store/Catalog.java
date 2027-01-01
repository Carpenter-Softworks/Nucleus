package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * What the web UI reads of the index: the methods of {@link CatalogIndex}, with what a deny rule covers marked (ADR-24,
 * ADR-37). Safe for concurrent use.
 */
public final class Catalog {

    private final CatalogIndex index;
    private final DenyRules rules;

    /** Reads this index and marks by these rules. */
    public Catalog(final CatalogIndex index, final DenyRules rules) {
        this.index = index;
        this.rules = rules;
    }

    /** As {@link CatalogIndex#stored}. */
    public long stored() throws IOException {
        return this.index.stored();
    }

    /** As {@link CatalogIndex#holdings}. */
    public List<CatalogIndex.Holding> holdings(final Map<String, String> currentUpstreams) throws IOException {
        return this.index.holdings(currentUpstreams);
    }

    /**
     * As {@link CatalogIndex#children}, with each child marked that a rule covers. A name that ends in a slash is
     * marked if a path rule of the repository covers the directory, not for a rule that covers only something below it.
     * Any other name is marked if a path rule covers it, and otherwise if a rule names its content's digest or the one
     * that the content embeds.
     */
    public Listing children(final String repository, final String upstream, final String prefix,
            final Optional<String> after, final int limit) throws IOException {
        final var level = this.index.children(repository, upstream, prefix, after, limit);
        return new Listing(level.children().stream()
                .map(child -> new Row(child, this.deniedBy(repository, prefix, child))).toList(), level.more());
    }

    /**
     * As {@link CatalogIndex#newestFeeds}, with each feed marked that a rule covers: the first of a path rule of the
     * repository that covers the newest copy's path, or the feed's name if no copy is stored; a path rule that covers
     * the {@code .meta}; and a rule that names the digest of the newest copy or of the stored {@code .meta}.
     */
    public List<FeedRow> newestFeeds(final String repository, final String upstream) throws IOException {
        return this.index.newestFeeds(repository, upstream).stream()
                .map(feed -> new FeedRow(feed, this.deniedBy(repository, feed))).toList();
    }

    private Optional<String> deniedBy(final String repository, final String prefix, final CatalogIndex.Child child) {
        final var name = child.name();
        final var path = prefix + (name.endsWith("/") ? name.substring(0, name.length() - 1) : name);
        return this.rules.ruleFor(repository, path).or(() -> child.entry()
                .flatMap(entry -> this.rules.ruleFor(CacheEntry.digests(entry.sha256(), entry.embedded()))));
    }

    private Optional<String> deniedBy(final String repository, final CatalogIndex.Feed feed) {
        final var path = feed.newest().map(CatalogIndex.Stored::path).orElse(feed.name());
        return this.rules.ruleFor(repository, path).or(() -> this.rules.ruleFor(repository, feed.meta()))
                .or(() -> Stream.of(feed.newest(), feed.storedMeta()).flatMap(Optional::stream)
                        .flatMap(stored -> this.rules.ruleFor(Set.of(stored.sha256())).stream()).findFirst());
    }

    /**
     * One level of a repository's paths, see {@link CatalogIndex.Children}.
     *
     * @param rows
     *            the names, in order
     * @param more
     *            whether names follow after the last one given
     */
    public record Listing(List<Row> rows, boolean more) {

        /** Copies the list. */
        public Listing {
            rows = List.copyOf(rows);
        }
    }

    /**
     * One name and whether it is denied.
     *
     * @param child
     *            the name and what is stored under it
     * @param deniedBy
     *            the rule that covers it, as {@link DeniedException#rule} would name it; empty if none does
     */
    public record Row(CatalogIndex.Child child, Optional<String> deniedBy) {
    }

    /**
     * One data feed and whether it is denied.
     *
     * @param feed
     *            the feed and what is stored of it
     * @param deniedBy
     *            the rule that covers it, as {@link DeniedException#rule} would name it; empty if none does
     */
    public record FeedRow(CatalogIndex.Feed feed, Optional<String> deniedBy) {
    }
}
