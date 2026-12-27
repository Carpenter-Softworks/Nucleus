package de.vptr.nucleus.app.ui;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.http.RequestPath;
import de.vptr.nucleus.core.store.Catalog;
import de.vptr.nucleus.core.store.CatalogIndex.Entry;

/**
 * What a listing of one level of a repository's paths shows, formatted: {@code templates/browse.html} only places these
 * values. An empty text stands for nothing to show, and for no link.
 */
record BrowsePage(String repository, String prefix, String up, List<Row> rows, String next, String start) {

    /** What the path of every listing begins with. */
    static final String ROOT = "/browse/";
    private static final int PAGE = 100;

    /** One name; a directory has none of the values of a file, and a file has no link. */
    record Row(String name, String link, String entries, String size, String latestFetch, String verification,
            String contentType, String sha256, String lastUsed, String denied) {
    }

    /**
     * The listing that a path names. Empty if it names none: the repository is not one that is served, the path does
     * not end in a slash, or there is nothing to list.
     *
     * @param upstreams
     *            by repository name, what each repository that is served caches under
     * @param path
     *            a checked request path that begins with {@link #ROOT}
     * @param after
     *            the name after which the listing goes on; empty for its start
     */
    static Optional<BrowsePage> of(final Catalog catalog, final Map<String, String> upstreams, final String path,
            final Optional<String> after) throws IOException {
        final var below = path.substring(ROOT.length());
        final var slash = below.indexOf('/');
        if (slash < 0 || !below.endsWith("/")) {
            return Optional.empty();
        }
        final var repository = below.substring(0, slash);
        final var prefix = below.substring(slash + 1);
        final var upstream = upstreams.get(repository);
        if (upstream == null) {
            return Optional.empty();
        }
        final var listing = catalog.children(repository, upstream, prefix, after, PAGE);
        if (listing.rows().isEmpty()) {
            return Optional.empty();
        }
        final var up = prefix.isEmpty() ? "/cache" : path.substring(0, path.lastIndexOf('/', path.length() - 2) + 1);
        final var rows = listing.rows().stream().map(row -> row(path, row)).toList();
        // A space as %20: a "+" is read as a space too, but not by everyone.
        final var next =
                listing.more()
                        ? path + "?after="
                                + URLEncoder.encode(rows.getLast().name(), StandardCharsets.UTF_8).replace("+", "%20")
                        : "";
        return Optional.of(new BrowsePage(repository, prefix, up, rows, next, after.isPresent() ? path : ""));
    }

    private static Row row(final String path, final Catalog.Row row) {
        final var child = row.child();
        final var name = child.name();
        final var link = path + name;
        // Only a directory's, and only if a request for it arrives as the same path.
        final var linked = name.endsWith("/") && RequestPath.canonical(link).equals(Optional.of(link));
        final var entry = child.entry();
        return new Row(name, linked ? link : "", Long.toString(child.entries()), Display.amount(child.bytes()),
                Display.time(child.latestFetch()), entry.map(file -> level(file.verification())).orElse(""),
                entry.flatMap(Entry::contentType).orElse(""), entry.map(file -> file.sha256().toString()).orElse(""),
                entry.map(file -> Display.time(file.accessedAt())).orElse(""), Display.denial(row.deniedBy()));
    }

    private static String level(final Verification verification) {
        return switch (verification) {
            case UNVERIFIED -> "not verified";
            case CORRUPTION_CHECKED -> "checked for corruption";
            case VERIFIED -> "verified";
        };
    }
}
