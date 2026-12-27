package de.vptr.nucleus.app.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Store;
import de.vptr.nucleus.core.store.Recovered;
import de.vptr.nucleus.core.upstream.MirrorHealth;

class StatusPageTest {

    private static final Instant SINCE = Instant.parse("2026-12-27T04:00:00Z");
    private static final Instant ANSWERED = Instant.parse("2026-12-27T04:26:07Z");
    private static final Instant FAILED = Instant.parse("2026-12-27T04:30:00Z");
    private static final Recovered NOTHING = new Recovered(0, 0, 0);

    @Test
    void listsRepositoriesAndMirrorsInConfiguredOrder() {
        final var config = config(repository("zulu", Format.MAVEN, Set.of("ci"), Optional.of(200L << 30)),
                repository("pypi", Format.PYPI, Set.of(Repository.ANONYMOUS), Optional.empty()),
                repository("alpha", Format.NPM, Set.of(Repository.ANONYMOUS), Optional.empty()));
        final var failure = Optional.of(new MirrorHealth.Failure(FAILED, "no answer from a.example.net"));
        final var health =
                Map.of("alpha", List.of(new MirrorHealth("d.example.net", Optional.empty(), Optional.empty())), "zulu",
                        List.of(new MirrorHealth("a.example.net:8443", Optional.empty(), failure),
                                new MirrorHealth("b.example.net", Optional.of(ANSWERED), Optional.empty()),
                                new MirrorHealth("c.example.net", Optional.of(ANSWERED), failure)));
        final var page = StatusPage.of(config, health, SINCE, 3, 16, NOTHING);

        assertEquals("2026-12-27 04:00:00 UTC", page.since());
        assertEquals("3", page.running());
        assertEquals("16", page.limit());
        assertEquals("1536 MiB", page.quota());
        assertEquals(List.of(
                new StatusPage.RepositoryRow("zulu", "maven", "https://zulu.example.org/", "needs a token", "200 GiB",
                        "10 minutes", "1 day"),
                new StatusPage.RepositoryRow("pypi", "pypi, not served yet", "https://pypi.example.org/", "anonymous",
                        "none of its own", "10 minutes", "1 day"),
                new StatusPage.RepositoryRow("alpha", "npm", "https://alpha.example.org/", "anonymous",
                        "none of its own", "10 minutes", "1 day")),
                page.repositories());
        final var failed = "last failed at 2026-12-27 04:30:00 UTC: no answer from a.example.net";
        final var answered = "last answered at 2026-12-27 04:26:07 UTC";
        assertEquals(
                List.of(new StatusPage.MirrorRow("zulu", "a.example.net:8443", "", failed),
                        new StatusPage.MirrorRow("zulu", "b.example.net", answered, ""),
                        new StatusPage.MirrorRow("zulu", "c.example.net", answered, failed),
                        new StatusPage.MirrorRow("alpha", "d.example.net", "not asked since the start", "")),
                page.mirrors());
    }

    @ParameterizedTest
    @CsvSource({ "0, 0, 0", "1, 0, 0", "0, 2, 0", "0, 0, 3" })
    void saysWhatRecoveryRemoved(final int temporary, final int unreferenced, final int damaged) {
        final var page =
                StatusPage.of(config(), Map.of(), SINCE, 0, 16, new Recovered(temporary, unreferenced, damaged));
        assertEquals(
                temporary + unreferenced + damaged == 0 ? "At its start nucleus found nothing to remove from the store."
                        : "At its start nucleus removed " + temporary + " temporary files, " + unreferenced
                                + " files that no entry referred to, and the entries of " + damaged
                                + " contents whose file was missing or of another size.",
                page.recovery());
    }

    private static NucleusConfig config(final Repository... repositories) {
        return new NucleusConfig(List.of(repositories), List.of(), new Store(Path.of("/store"), 1536L << 20), Set.of(),
                Optional.empty());
    }

    private static Repository repository(final String name, final Format format, final Set<String> access,
            final Optional<Long> quota) {
        return new Repository(name, format, URI.create("https://" + name + ".example.org/"), access, List.of(), quota,
                new Freshness(Duration.ofMinutes(10), Duration.ofDays(1), false), Set.of());
    }
}
