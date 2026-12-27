package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Verification;

/**
 * What the index records, for showing it: the read-only counterpart of {@link CacheIndex}. No method changes anything
 * in the index, an entry's time of last use included. Implementations are safe for concurrent use. A failure to read
 * the index throws {@link IOException}. Deny rules are not applied here; {@link Catalog} marks what they cover.
 */
public interface CatalogIndex {

    /** The bytes of all contents that the index records, each content counted once. */
    long stored() throws IOException;

    /**
     * What each repository holds: one element for each repository that has at least one entry, in the order of the
     * names, also for a repository that the map does not name.
     *
     * @param currentUpstreams
     *            by repository name, the identity that the repository caches under now ({@link ResourceKey#upstream()})
     */
    List<Holding> holdings(Map<String, String> currentUpstreams) throws IOException;

    /**
     * One level below a prefix, of the entries under one upstream identity: each name once, in the order of the names'
     * UTF-8 bytes. A file {@code a} and a directory {@code a/} are two names. An entry whose path is the prefix itself,
     * which a path with a trailing slash can be, is no child of it.
     *
     * @param repository
     *            the repository's name
     * @param upstream
     *            the identity that the entries are cached under
     * @param prefix
     *            empty for the root, otherwise a path that ends in a slash
     * @param after
     *            the name after which to go on, in that order; empty for the start
     * @param limit
     *            the most children to give
     */
    Children children(String repository, String upstream, String prefix, Optional<String> after, int limit)
            throws IOException;

    /**
     * For a repository of NVD's data feeds, each feed that has a stored copy or a stored {@code .meta} under this
     * upstream identity, with its newest stored copy, in the order of the feeds' names' UTF-8 bytes.
     *
     * @param repository
     *            the repository's name
     * @param upstream
     *            the identity that the entries are cached under
     */
    List<Feed> newestFeeds(String repository, String upstream) throws IOException;

    /**
     * What one repository holds, under every upstream identity.
     *
     * @param repository
     *            the repository's name
     * @param entries
     *            all its entries
     * @param bytes
     *            the bytes of its contents, each content counted once
     * @param latestFetch
     *            when the newest of its entries was fetched
     * @param earlierEntries
     *            those of the entries that are under another identity than the current one; all of them if none is
     *            known for the repository
     */
    record Holding(String repository, long entries, long bytes, Instant latestFetch, long earlierEntries) {
    }

    /**
     * One level of a repository's paths.
     *
     * @param children
     *            the names, in order
     * @param more
     *            whether names follow after the last one given
     */
    record Children(List<Child> children, boolean more) {

        /** Copies the list. */
        public Children {
            children = List.copyOf(children);
        }
    }

    /**
     * One name directly below a prefix.
     *
     * @param name
     *            one segment of a path. With a slash at its end it stands for everything below it; any other name is
     *            one entry
     * @param entries
     *            how many entries the name stands for, 1 for an entry
     * @param bytes
     *            the entry's size; for a name that ends in a slash, the bytes of the contents below it, each content
     *            counted once
     * @param latestFetch
     *            when the entry, or the newest of the entries below the name, was fetched
     * @param entry
     *            what else is recorded of the entry; empty exactly for a name that ends in a slash
     */
    record Child(String name, long entries, long bytes, Instant latestFetch, Optional<Entry> entry) {
    }

    /**
     * What else the index records of one entry, see {@link CacheEntry}.
     *
     * @param sha256
     *            the content's digest
     * @param verification
     *            the level the content reached when it was fetched
     * @param contentType
     *            the media type that the upstream gave, if it is usable
     * @param accessedAt
     *            when the entry was last used, to the hour
     */
    record Entry(Digest sha256, Verification verification, Optional<String> contentType, Instant accessedAt) {
    }

    /**
     * One data feed and what is stored of it.
     *
     * @param name
     *            the feed's path in the repository, such as {@code nvdcve-2.0-2024.json.gz}
     * @param meta
     *            the path of the {@code .meta} beside it, such as {@code nvdcve-2.0-2024.meta}
     * @param newest
     *            the newest stored copy; empty if only the {@code .meta} is stored
     * @param metaFetchedAt
     *            when the stored {@code .meta} was fetched; empty if none is stored
     */
    record Feed(String name, String meta, Optional<Copy> newest, Optional<Instant> metaFetchedAt) {
    }

    /**
     * One stored copy of a feed. The newest copy is the one that was fetched last.
     *
     * @param lastModified
     *            the date under which it is cached, as it stands in the path: the copy's path is the feed's name, a
     *            slash and this
     * @param fetchedAt
     *            when it was fetched
     * @param sha256
     *            its content's digest
     */
    record Copy(String lastModified, Instant fetchedAt, Digest sha256) {
    }
}
