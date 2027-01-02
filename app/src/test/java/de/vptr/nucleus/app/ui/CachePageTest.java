package de.vptr.nucleus.app.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.config.Downloads;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Limits;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Store;
import de.vptr.nucleus.core.store.Catalog;
import de.vptr.nucleus.core.store.CatalogIndex.Children;
import de.vptr.nucleus.core.store.CatalogIndex.Feed;
import de.vptr.nucleus.core.store.CatalogIndex.Holding;
import de.vptr.nucleus.core.store.CatalogIndex.Stored;
import de.vptr.nucleus.core.store.DenyRules;

class CachePageTest {

    private static final Instant FETCHED = Instant.parse("2026-12-27T04:26:07Z");
    private static final String TIME = "2026-12-27 04:26:07 UTC";
    private static final String GONE = "no longer served, goes when room is needed";
    private static final Children NO_CHILDREN = new Children(List.of(), false);

    @Test
    void listsRepositoriesInConfiguredOrderAndTheOthersApart() throws IOException {
        final var config = config(repository("zulu", Format.MAVEN, Set.of("ci")),
                repository("empty", Format.NPM, Set.of(Repository.ANONYMOUS)),
                repository("moved", Format.NPM, Set.of(Repository.ANONYMOUS)),
                repository("images", Format.OCI, Set.of(Repository.ANONYMOUS)));
        final var index = new FixedIndex(1536,
                List.of(new Holding("gone", 4, 2048, FETCHED, 4), new Holding("images", 2, 7, FETCHED, 2),
                        new Holding("moved", 3, 1, FETCHED, 3), new Holding("zulu", 5, 1L << 30, FETCHED, 1)),
                NO_CHILDREN, Map.of());
        final var page = CachePage.of(config, Map.of("zulu", "z", "empty", "e", "moved", "m"),
                new Catalog(index, new DenyRules(Set.of(), Map.of())));

        assertEquals("1.5 KiB", page.stored());
        assertEquals("200 GiB", page.quota());
        assertEquals(
                List.of(new CachePage.RepositoryRow("zulu", "/browse/zulu/", "5", "1.0 GiB", TIME, "1: " + GONE),
                        new CachePage.RepositoryRow("empty", "", "0", "0 bytes", "", ""),
                        new CachePage.RepositoryRow("moved", "", "3", "1 byte", TIME, "3: " + GONE),
                        new CachePage.RepositoryRow("images", "", "2", "7 bytes", TIME, "2: " + GONE)),
                page.repositories());
        assertEquals(List.of(new CachePage.RepositoryRow("gone", "", "4", "2.0 KiB", TIME, "4: " + GONE)),
                page.unconfigured());
        // No repository of NVD.
        assertEquals(List.of(), page.feeds());
        assertEquals(List.of(), page.withoutFeeds());
        assertEquals(List.of(), index.asked());
    }

    @Test
    void listsFeedsOfServedNvdRepositories() throws IOException {
        final var date = "2026-12-26T03:00:00Z";
        final var metaTime = "2026-12-27 04:27:07 UTC";
        final var sha256 = FixedIndex.sha256('a');
        final var index = new FixedIndex(0, List.of(), NO_CHILDREN,
                Map.of("nvd", List.of(
                        new Feed("a.json.gz", "a.meta", Optional.of(new Stored("a.json.gz/" + date, FETCHED, sha256)),
                                Optional.of(new Stored("a.meta", FETCHED.plusSeconds(60), sha256))),
                        new Feed("b.json.gz", "b.meta", Optional.empty(),
                                Optional.of(new Stored("b.meta", FETCHED.plusSeconds(60), sha256))),
                        new Feed("c.json.gz", "c.meta", Optional.of(new Stored("c.json.gz/" + date, FETCHED, sha256)),
                                Optional.empty()))));
        final var config = config(repository("nvd", Format.NVD, Set.of(Repository.ANONYMOUS)),
                repository("bare", Format.NVD, Set.of(Repository.ANONYMOUS)),
                repository("unserved", Format.NVD, Set.of(Repository.ANONYMOUS)));
        final var page = CachePage.of(config, Map.of("nvd", "n", "bare", "b"),
                new Catalog(index, new DenyRules(Set.of(), Map.of("nvd", Set.of("c.json.gz")))));

        assertEquals(
                List.of(new CachePage.FeedRow("nvd", "a.json.gz", date, TIME, metaTime, ""),
                        new CachePage.FeedRow("nvd", "b.json.gz", "not stored", "not stored", metaTime, ""),
                        new CachePage.FeedRow("nvd", "c.json.gz", date, TIME, "not stored", "denied by c.json.gz")),
                page.feeds());
        assertEquals(List.of("bare"), page.withoutFeeds());
        assertEquals(List.of("nvd n", "bare b"), index.asked());
    }

    private static NucleusConfig config(final Repository... repositories) {
        return new NucleusConfig(List.of(repositories), List.of(), new Store(Path.of("/store"), 200L << 30),
                Downloads.DEFAULTS, Limits.DEFAULTS, Set.of(), Optional.empty());
    }

    private static Repository repository(final String name, final Format format, final Set<String> access) {
        return new Repository(name, format, URI.create("https://" + name + ".example.org/"), access, List.of(),
                Optional.empty(), new Freshness(Duration.ofMinutes(10), Duration.ofDays(1), false), Set.of(),
                Optional.empty());
    }
}
