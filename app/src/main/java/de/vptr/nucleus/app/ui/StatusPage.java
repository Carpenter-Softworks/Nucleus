package de.vptr.nucleus.app.ui;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.store.Recovered;
import de.vptr.nucleus.core.upstream.MirrorHealth;

/** What the status page shows, formatted: {@code templates/status.html} only places these values. */
record StatusPage(String since, String running, String limit, String quota, String recovery,
        List<RepositoryRow> repositories, List<MirrorRow> mirrors) {

    record RepositoryRow(String name, String format, String address, String readers, String quota, String ttl,
            String maxStale) {
    }

    record MirrorRow(String repository, String host, String lastAnswer, String lastFailure) {
    }

    /**
     * The page for this configuration. A repository that {@code health} does not name is not served.
     *
     * @param health
     *            the health of the mirrors of each repository that is served, by its name
     * @param since
     *            when the JVM started
     * @param running
     *            the downloads that run now, of at most {@code limit}
     */
    static StatusPage of(final NucleusConfig config, final Map<String, List<MirrorHealth>> health, final Instant since,
            final int running, final int limit, final Recovered recovered) {
        final var repositories = config.repositories().stream()
                .map(repository -> row(repository, health.containsKey(repository.name()))).toList();
        final var mirrors = config.repositories().stream()
                .flatMap(repository -> rows(repository.name(), health.getOrDefault(repository.name(), List.of())))
                .toList();
        return new StatusPage(Display.time(since), Integer.toString(running), Integer.toString(limit),
                Display.size(config.store().quota()), recovery(recovered), repositories, mirrors);
    }

    private static String recovery(final Recovered recovered) {
        return recovered.equals(Recovered.NOTHING) ? "At its start nucleus found nothing to remove from the store."
                : "At its start nucleus removed " + recovered.inWords() + ".";
    }

    /** The mirrors in the order they are asked. Two of them may be below different paths of one host. */
    private static Stream<MirrorRow> rows(final String repository, final List<MirrorHealth> mirrors) {
        return IntStream.range(0, mirrors.size()).mapToObj(index -> row(repository, mirrors.get(index),
                mirrors.size() == 1 ? "" : " (" + (index + 1) + " of " + mirrors.size() + ")"));
    }

    private static RepositoryRow row(final Repository repository, final boolean served) {
        final var format = repository.format().toString();
        return new RepositoryRow(repository.name(), served ? format : format + ", not served yet",
                repository.publicUrl().toString(), repository.isAnonymous() ? "anonymous" : "needs a token",
                repository.quota().map(Display::size).orElse("none of its own"),
                Display.duration(repository.freshness().ttl()), Display.duration(repository.freshness().maxStale()));
    }

    private static MirrorRow row(final String repository, final MirrorHealth mirror, final String place) {
        final var answer = mirror.answeredAt().map(at -> "last answered at " + Display.time(at))
                .orElse(mirror.lastFailure().isPresent() ? "" : "no answer and no failure since the start");
        final var failure = mirror.lastFailure()
                .map(last -> "last failed at " + Display.time(last.at()) + ": " + last.reason()).orElse("");
        return new MirrorRow(repository, mirror.host() + place, answer, failure);
    }
}
