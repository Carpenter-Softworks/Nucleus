package de.vptr.nucleus.app.ui;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.store.Catalog;
import de.vptr.nucleus.core.store.CatalogIndex.Copy;
import de.vptr.nucleus.core.store.CatalogIndex.Holding;

/**
 * What the page about the cache shows, formatted: {@code templates/cache.html} only places these values. An empty text
 * stands for nothing to show.
 */
record CachePage(String stored, String quota, List<RepositoryRow> repositories, List<RepositoryRow> unconfigured,
        List<FeedRow> feeds, List<String> withoutFeeds) {

    private static final String GONE = "no longer served, goes when room is needed";
    private static final String NOT_STORED = "not stored";

    /** One repository; {@code link} is empty if nothing of it can be listed. */
    record RepositoryRow(String name, String link, String entries, String size, String latestFetch, String earlier) {
    }

    record FeedRow(String repository, String feed, String date, String fetched, String metaFetched, String denied) {
    }

    /**
     * The page for this configuration and what the index holds.
     *
     * @param upstreams
     *            by repository name, what each repository that is served caches under
     */
    static CachePage of(final NucleusConfig config, final Map<String, String> upstreams, final Catalog catalog)
            throws IOException {
        final var stored = catalog.stored();
        final var holdings = catalog.holdings(upstreams).stream().collect(
                Collectors.toMap(Holding::repository, Function.identity(), (first, _) -> first, LinkedHashMap::new));
        final var repositories = config.repositories().stream()
                .map(repository -> row(repository.name(), Optional.ofNullable(holdings.remove(repository.name()))))
                .toList();
        // What is left is of repositories that the configuration does not name.
        final var unconfigured = holdings.values().stream().map(CachePage::unconfigured).toList();
        final var feeds = new ArrayList<FeedRow>();
        final var withoutFeeds = new ArrayList<String>();
        for (final var repository : config.repositories()) {
            final var name = repository.name();
            final var upstream = upstreams.get(name);
            if (repository.format() == Format.NVD && upstream != null) {
                final var found = catalog.newestFeeds(name, upstream);
                if (found.isEmpty()) {
                    withoutFeeds.add(name);
                }
                found.forEach(feed -> feeds.add(row(name, feed)));
            }
        }
        return new CachePage(Display.amount(stored), Display.size(config.store().quota()), repositories, unconfigured,
                List.copyOf(feeds), List.copyOf(withoutFeeds));
    }

    private static RepositoryRow row(final String name, final Optional<Holding> holding) {
        final var earlier = holding.map(Holding::earlierEntries).orElse(0L);
        final var entries = holding.map(Holding::entries).orElse(0L);
        return new RepositoryRow(name, entries > earlier ? BrowsePage.ROOT + name + "/" : "", Long.toString(entries),
                Display.amount(holding.map(Holding::bytes).orElse(0L)),
                holding.map(held -> Display.time(held.latestFetch())).orElse(""),
                earlier == 0 ? "" : earlier + ": " + GONE);
    }

    private static FeedRow row(final String repository, final Catalog.FeedRow row) {
        final var feed = row.feed();
        return new FeedRow(repository, feed.name(), feed.newest().map(Copy::lastModified).orElse(NOT_STORED),
                feed.newest().map(copy -> Display.time(copy.fetchedAt())).orElse(NOT_STORED),
                feed.metaFetchedAt().map(Display::time).orElse(NOT_STORED), Display.denial(row.deniedBy()));
    }

    private static RepositoryRow unconfigured(final Holding holding) {
        return new RepositoryRow(holding.repository(), "", Long.toString(holding.entries()),
                Display.amount(holding.bytes()), Display.time(holding.latestFetch()), GONE);
    }
}
