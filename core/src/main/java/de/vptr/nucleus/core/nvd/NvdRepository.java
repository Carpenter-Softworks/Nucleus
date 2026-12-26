package de.vptr.nucleus.core.nvd;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;

/**
 * One NVD repository of the configuration: how its {@code .meta} files and its data feeds are cached and fetched. Safe
 * for concurrent use.
 *
 * <p>
 * A {@code .meta} is content that can change. A feed is cached under its name and the date in the stored {@code .meta},
 * and is not asked for again under that date. When it has to be fetched, the mirror is first asked for its own
 * {@code .meta}, and the feed is checked against that one as it arrives.
 */
public final class NvdRepository implements Closeable {

    /**
     * The most that a {@code .meta} may hold. No more than a small body, which gets a minute: a {@code .meta} is read
     * whole before the fill can watch it. {@code FillResponder.read} takes no more either.
     */
    private static final int MAX_META = 64 * 1024;

    /** The {@code .meta} of a mirror: the response that passes it on as it is, and what it says. */
    private record Meta(UpstreamResponse response, FeedMeta says) {
    }

    private final String name;
    private final long largestFile;
    private final Freshness freshness;
    private final Mirrors mirrors;

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param largestFile
     *            the most bytes a feed may hold, packed
     * @param bodyTime
     *            as for {@link Mirrors}; a {@code .meta} gets less, since it may hold 64 KiB at most
     */
    public NvdRepository(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime) throws GeneralSecurityException, IOException {
        this.name = repository.name();
        this.largestFile = largestFile;
        this.freshness = repository.freshness();
        this.mirrors = new Mirrors(repository.upstreams(), listener, bodyTime);
    }

    /**
     * What the {@code .meta} is cached under. It can change, as often as the repository's freshness says.
     *
     * @param file
     *            a {@code .meta}, or the feed whose {@code .meta} is meant
     */
    public Resource meta(final NvdFile file) {
        return this.resource(file.meta().path(), Optional.of(this.freshness));
    }

    /**
     * Where a fill gets the {@code .meta} from: the first mirror that answers. Anything that is no {@code .meta} is
     * refused.
     *
     * @param file
     *            as for {@link #meta}
     */
    public ContentSource metaSource(final NvdFile file) {
        final var path = file.meta().path();
        return () -> this.mirrors.ask(mirror -> metaOf(mirror, path).response());
    }

    /**
     * What the feed of that date is cached under. It stays cached until it is evicted, and its first use is not
     * recorded: what a mirror gives for a date can be a newer feed (see {@link #feedSource}), and a first use on record
     * would later refuse the genuine one. Its hash is not of the packed bytes that are stored, so the store has no
     * digest to check.
     *
     * @param asked
     *            what the stored {@code .meta} says
     * @throws IllegalArgumentException
     *             if the file is a {@code .meta}
     */
    public Resource feed(final NvdFile file, final FeedMeta asked) {
        requireFeed(file);
        return this.resource(file.path() + "/" + asked.lastModified(), Freshness.UNTIL_EVICTED);
    }

    /**
     * Where a fill gets the feed of that date from: the first mirror that answers, which gives its {@code .meta} and
     * the feed that belongs to it. That feed may be newer than the one asked for, never older. A mirror whose
     * {@code .meta} has the date asked for and another hash is refused.
     *
     * @param asked
     *            as for {@link #feed}
     * @throws IllegalArgumentException
     *             if the file is a {@code .meta}
     */
    public ContentSource feedSource(final NvdFile file, final FeedMeta asked) {
        requireFeed(file);
        return () -> this.mirrors.ask(mirror -> this.pair(mirror, file, asked));
    }

    private Resource resource(final String path, final Optional<Freshness> current) {
        return new Resource(new ResourceKey(this.name, this.mirrors.identity(), path), current,
                Verification.UNVERIFIED);
    }

    private static void requireFeed(final NvdFile file) {
        if (file.isMeta()) {
            throw new IllegalArgumentException("Not a feed");
        }
    }

    /** Reads the mirror's {@code .meta} whole and checks that it is one. */
    private static Meta metaOf(final Mirrors.Mirror mirror, final String path) throws IOException {
        try (var answer = mirror.get(path, "*/*", MAX_META)) {
            UpstreamResponse.requireContent(mirror, answer);
            final var bytes = answer.body().readAllBytes();
            final var says = FeedMeta.parse(bytes)
                    .orElseThrow(() -> new IOException(mirror.host() + ": not the .meta that was asked for"));
            return new Meta(new UpstreamResponse(new ByteArrayInputStream(bytes), OptionalLong.of(bytes.length),
                    answer.contentType(), Set.of()), says);
        }
    }

    /**
     * The feed with the {@code .meta} that it is checked against. The two are asked for once more if they do not belong
     * together, which the feed's length tells before it is read.
     */
    private UpstreamResponse pair(final Mirrors.Mirror mirror, final NvdFile file, final FeedMeta asked)
            throws IOException {
        var feed = this.attempt(mirror, file, asked);
        if (feed.isEmpty()) {
            feed = this.attempt(mirror, file, asked);
        }
        return feed
                .orElseThrow(() -> new IOException(mirror.host() + ": a feed and a .meta that do not belong together"));
    }

    /**
     * Empty if the feed declares another length than the {@code .meta} names. The feed is not asked for if that
     * {@code .meta} is older than the stored one, or of its date with another hash.
     */
    @SuppressWarnings("PMD.UseTryWithResources") // the answer stays open if it is handed on
    private Optional<UpstreamResponse> attempt(final Mirrors.Mirror mirror, final NvdFile file, final FeedMeta asked)
            throws IOException {
        final var says = metaOf(mirror, file.meta().path()).says();
        if (says.lastModified().isBefore(asked.lastModified())) {
            throw new IOException(mirror.host() + ": a feed older than the .meta that is stored");
        }
        if (says.lastModified().equals(asked.lastModified()) && !says.sha256().equals(asked.sha256())) {
            throw new UntrustedContentException(mirror.host() + ": a .meta of the stored date that names another hash");
        }
        final var answer = mirror.get(file.path(), "*/*", this.largestFile);
        var feed = Optional.<UpstreamResponse>empty();
        try {
            UpstreamResponse.requireContent(mirror, answer);
            final var length = answer.length();
            if (length.isEmpty() || length.getAsLong() == says.gzSize()) {
                feed = Optional.of(new UpstreamResponse(new FeedBody(answer.body(), says, mirror.host()), length,
                        answer.contentType(), Set.of()));
            }
            return feed;
        } finally {
            if (feed.isEmpty()) {
                answer.close();
            }
        }
    }

    @Override
    public void close() throws IOException {
        this.mirrors.close();
    }
}
