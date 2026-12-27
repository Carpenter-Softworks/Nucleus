package de.vptr.nucleus.app.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.store.CatalogIndex;

/** An index with fixed answers, which keeps what it was asked. */
final class FixedIndex implements CatalogIndex {

    private final long stored;
    private final List<Holding> holdings;
    private final Children level;
    private final Map<String, List<Feed>> feeds;
    private final List<String> asked = new ArrayList<>();

    FixedIndex(final long stored, final List<Holding> holdings, final Children level,
            final Map<String, List<Feed>> feeds) {
        this.stored = stored;
        this.holdings = holdings;
        this.level = level;
        this.feeds = feeds;
    }

    List<String> asked() {
        return this.asked;
    }

    @Override
    public long stored() {
        return this.stored;
    }

    @Override
    public List<Holding> holdings(final Map<String, String> currentUpstreams) {
        return this.holdings;
    }

    @Override
    public Children children(final String repository, final String upstream, final String prefix,
            final Optional<String> after, final int limit) {
        this.asked.add(String.join(" ", repository, upstream, prefix, after.toString(), Integer.toString(limit)));
        return this.level;
    }

    @Override
    public List<Feed> newestFeeds(final String repository, final String upstream) {
        this.asked.add(repository + " " + upstream);
        return this.feeds.getOrDefault(repository, List.of());
    }

    /** A digest of this hex digit alone. */
    static Digest sha256(final char digit) {
        return new Digest(DigestAlgorithm.SHA256, String.valueOf(digit).repeat(64));
    }
}
