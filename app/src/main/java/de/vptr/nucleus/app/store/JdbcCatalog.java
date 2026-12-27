package de.vptr.nucleus.app.store;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.stream.Stream;

import javax.sql.DataSource;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.jboss.logging.Logger;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.nvd.NvdFile;
import de.vptr.nucleus.core.store.CatalogIndex;

/**
 * What the cache index in PostgreSQL holds, for showing it. Each method is one SELECT. Only {@value #READS} of them run
 * at once and a further one fails without waiting, so that showing the index never takes the connection pool from
 * downloads.
 */
@Singleton
public final class JdbcCatalog implements CatalogIndex {

    private static final Logger LOG = Logger.getLogger(JdbcCatalog.class);
    private static final int TIMEOUT_SECONDS = 10;
    private static final int READS = 2;

    private static final String STORED = """
            SELECT coalesce(sum(size), 0) AS bytes FROM blob
            """;

    /** The inner query has one row for each content of a repository, so that its size is counted once. */
    private static final String HOLDINGS = """
            SELECT repository, sum(entries) AS entries, sum(size) AS bytes, max(latest) AS latest,
                sum(earlier) AS earlier
            FROM (
                SELECT repository, sha256, size, count(*) AS entries, max(fetched_at) AS latest,
                    count(*) FILTER (WHERE upstream IS DISTINCT FROM identity) AS earlier
                FROM cache_entry JOIN blob USING (sha256)
                LEFT JOIN unnest(?::text[], ?::text[]) AS current (repository, identity) USING (repository)
                GROUP BY repository, sha256, size
            ) AS contents
            GROUP BY repository ORDER BY repository COLLATE "C"
            """;

    /**
     * A name is the rest of a path up to and including its first slash. An empty rest gives an empty name, which is
     * never greater than the one to go on after. The middle query has one row for each content below a name, so that
     * its size is counted once. A name without a slash is one entry, so each {@code min} of its columns is that entry's
     * value.
     */
    private static final String CHILDREN = """
            SELECT name, sum(entries) AS entries, sum(size) AS bytes, max(latest) AS latest, min(sha256) AS sha256,
                min(verification) AS verification, min(content_type) AS content_type,
                min(accessed_at) AS accessed_at
            FROM (
                SELECT name, sha256, size, count(*) AS entries, max(fetched_at) AS latest,
                    min(verification) AS verification, min(content_type) AS content_type,
                    min(accessed_at) AS accessed_at
                FROM (
                    SELECT substring(substr(path, length(?) + 1) FROM '^[^/]*/?') COLLATE "C" AS name, sha256,
                        verification, content_type, fetched_at, accessed_at
                    FROM cache_entry
                    WHERE repository = ? AND upstream = ? AND starts_with(path, ?)
                ) AS below JOIN blob USING (sha256)
                WHERE name > ?
                GROUP BY name, sha256, size
            ) AS contents
            GROUP BY name ORDER BY name LIMIT ?
            """;

    /**
     * Of the paths that have at most one slash, and none at the end: for each first segment, the entry of that path,
     * and the newest of the entries below it.
     */
    private static final String NEWEST = """
            SELECT DISTINCT ON (split_part(path, '/', 1), strpos(path, '/') > 0) path, sha256, fetched_at
            FROM cache_entry
            WHERE repository = ? AND upstream = ? AND length(path) - length(replace(path, '/', '')) <= 1
                AND right(path, 1) <> '/'
            ORDER BY split_part(path, '/', 1), strpos(path, '/') > 0, fetched_at DESC, path COLLATE "C" DESC
            """;

    private final Statements statements;
    private final int limit;
    private final Semaphore reads = new Semaphore(READS);

    /** Uses a data source whose schema is migrated. */
    @Inject
    public JdbcCatalog(final DataSource dataSource) {
        this(dataSource, TIMEOUT_SECONDS);
    }

    /** With a limit in seconds that a test can wait for. */
    JdbcCatalog(final DataSource dataSource, final int limit) {
        this.statements = new Statements(dataSource, Statements.SILENCE_MARGIN_SECONDS);
        this.limit = limit;
    }

    @Override
    public long stored() throws IOException {
        return this.read(connection -> connection.prepareStatement(STORED), row -> row.getLong("bytes")).getFirst();
    }

    @Override
    public List<Holding> holdings(final Map<String, String> currentUpstreams) throws IOException {
        // One list, so that both arrays have the same order.
        final var current = List.copyOf(currentUpstreams.entrySet());
        return this.read(connection -> connection.prepareStatement(HOLDINGS),
                row -> new Holding(row.getString("repository"), row.getLong("entries"), row.getLong("bytes"),
                        Statements.instant(row, "latest"), row.getLong("earlier")),
                current.stream().map(Map.Entry::getKey).toArray(String[]::new),
                current.stream().map(Map.Entry::getValue).toArray(String[]::new));
    }

    @Override
    public Children children(final String repository, final String upstream, final String prefix,
            final Optional<String> after, final int limit) throws IOException {
        // One more than asked for, to see whether names follow.
        final var found = this.read(connection -> connection.prepareStatement(CHILDREN), JdbcCatalog::child, prefix,
                repository, upstream, prefix, after.orElse(""), limit + 1L);
        return new Children(found.stream().limit(limit).toList(), found.size() > limit);
    }

    @Override
    public List<Feed> newestFeeds(final String repository, final String upstream) throws IOException {
        // Both by the feed.
        final var copies = new HashMap<NvdFile, Copy>();
        final var metas = new HashMap<NvdFile, Instant>();
        for (final var stored : this.read(connection -> connection.prepareStatement(NEWEST),
                row -> new Stored(row.getString("path"), Statements.sha256(row), Statements.instant(row, "fetched_at")),
                repository, upstream)) {
            final var slash = stored.path().indexOf('/');
            // A .meta is cached under its path, a copy of a feed below the feed's.
            NvdFile.of(slash < 0 ? stored.path() : stored.path().substring(0, slash))
                    .filter(file -> file.isMeta() == slash < 0).ifPresent(file -> {
                        if (file.isMeta()) {
                            metas.put(file.feed(), stored.fetchedAt());
                        } else {
                            copies.put(file,
                                    new Copy(stored.path().substring(slash + 1), stored.fetchedAt(), stored.sha256()));
                        }
                    });
        }
        return Stream.concat(copies.keySet().stream(), metas.keySet().stream()).distinct()
                .sorted(Comparator.comparing(NvdFile::path)).map(feed -> new Feed(feed.path(), feed.meta().path(),
                        Optional.ofNullable(copies.get(feed)), Optional.ofNullable(metas.get(feed))))
                .toList();
    }

    private static Child child(final ResultSet row) throws SQLException {
        final var name = row.getString("name");
        final var entry = name.endsWith("/") ? Optional.<Entry>empty()
                : Optional.of(new Entry(Statements.sha256(row), Verification.valueOf(row.getString("verification")),
                        Optional.ofNullable(row.getString("content_type")), Statements.instant(row, "accessed_at")));
        return new Child(name, row.getLong("entries"), row.getLong("bytes"), Statements.instant(row, "latest"), entry);
    }

    private <T> List<T> read(final Statements.Preparation preparation, final Statements.RowReader<T> reader,
            final Object... parameters) throws IOException {
        if (!this.reads.tryAcquire()) {
            throw new IOException("Too many reads of the cache index at once");
        }
        try {
            return this.statements.query(this.limit, preparation, reader, parameters);
        } catch (final IOException e) {
            LOG.warn(("The cache index could not be read for showing it: SQL state " + Statements.sqlState(e))
                    .replaceAll("[\r\n]", "?"));
            throw e;
        } finally {
            this.reads.release();
        }
    }

    /** An entry of an NVD repository. */
    private record Stored(String path, Digest sha256, Instant fetchedAt) {
    }
}
