package de.vptr.nucleus.core.npm;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;

/**
 * One npm repository of the configuration: how each of its files is cached and fetched. Safe for concurrent use.
 *
 * <p>
 * A package document is passed on with its tarball links replaced by those of this repository. A tarball is fetched
 * from the link that the mirror's document of its version names, and checked against the digests named there.
 */
public final class NpmRepository implements Closeable {

    private final String name;
    private final URI publicUrl;
    private final Freshness freshness;
    private final long largestFile;
    private final Mirrors mirrors;

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param largestFile
     *            the most bytes a tarball or a document may hold, as the upstream sends it and as nucleus stores it
     * @param bodyTime
     *            as for {@link Mirrors}
     */
    public NpmRepository(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime) throws GeneralSecurityException, IOException {
        this.name = repository.name();
        this.publicUrl = repository.publicUrl();
        this.freshness = repository.freshness();
        this.largestFile = largestFile;
        this.mirrors = new Mirrors(repository.upstreams(), listener, bodyTime);
    }

    /**
     * What the file is cached under. A package document can change and needs no digest, since a registry names none for
     * it. A tarball never changes and needs at least a weak one.
     */
    public Resource resource(final NpmFile file) {
        final var key = new ResourceKey(this.name, this.mirrors.identity(), file.path());
        return switch (file) {
            case NpmFile.Metadata _ -> new Resource(key, Optional.of(this.freshness), Verification.UNVERIFIED);
            case NpmFile.Tarball _ -> new Resource(key, Optional.empty(), Verification.CORRUPTION_CHECKED);
        };
    }

    /**
     * Where a fill gets the file from: the first mirror that answers, which is asked for everything about it. A tarball
     * whose document names no digest that nucleus knows is advertised without one, which the store refuses for
     * {@link #resource}.
     */
    public ContentSource source(final NpmFile file) {
        return () -> this.mirrors.ask(mirror -> switch (file) {
            case NpmFile.Metadata metadata -> this.metadata(mirror, metadata);
            case NpmFile.Tarball tarball -> this.tarball(mirror, tarball);
        });
    }

    /** The document, rewritten while it is read, which leaves its length and digest unknown. */
    private UpstreamResponse metadata(final Mirrors.Mirror mirror, final NpmFile.Metadata metadata) throws IOException {
        final var answer = mirror.get(metadata.upstreamPath(), metadata.accept(), this.largestFile);
        try {
            UpstreamResponse.requireContent(mirror, answer);
            final var body = new RewrittenMetadata(answer.body(), this.largestFile,
                    version -> this.link(mirror, metadata.name(), version));
            return new UpstreamResponse(body, OptionalLong.empty(), answer.contentType(), Set.of());
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    private String link(final Mirrors.Mirror mirror, final String packageName, final String version)
            throws IOException {
        return NpmFile.Tarball.of(packageName, version).map(tarball -> tarball.link(this.publicUrl))
                .orElseThrow(() -> new IOException(mirror.host() + ": a version outside the grammar"));
    }

    private UpstreamResponse tarball(final Mirrors.Mirror mirror, final NpmFile.Tarball tarball) throws IOException {
        final var found = this.dist(mirror, tarball);
        // Both before the download, so that one that cannot be read costs none.
        final var digests = digests(mirror, found.dist());
        final var answer = mirror.get(url(mirror, found.dist()), "*/*", this.largestFile, found.fromOrigin());
        try {
            UpstreamResponse.requireContent(mirror, answer);
            return new UpstreamResponse(answer.body(), answer.length(), answer.contentType(), digests);
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /** What a document says of a tarball, and whether the mirror's own host sent that document. */
    private record Found(Dist dist, boolean fromOrigin) {
    }

    /** From the document of the one version, which is small; from that of the package if it cannot tell. */
    private Found dist(final Mirrors.Mirror mirror, final NpmFile.Tarball tarball) throws IOException {
        final var single = this.distOfVersion(mirror, tarball);
        if (single.isPresent()) {
            return single.get();
        }
        final var listing = tarball.listing();
        try (var answer = mirror.get(listing.upstreamPath(), listing.accept(), this.largestFile)) {
            UpstreamResponse.requireContent(mirror, answer);
            final var dist = Dist.ofPackage(answer.body(), tarball.version());
            return dist.map(said -> new Found(said, answer.fromOrigin())).orElseThrow(() -> {
                final var failure = mirror.host() + ": no such version";
                return mirror.first() ? FillException.notFound(failure) : FillException.notFoundAtFallback(failure);
            });
        }
    }

    /**
     * Empty if the mirror answers with another status than 200, with a {@code Content-Encoding}, with another version
     * or without a {@code dist} object. A mirror that is unavailable, a 5xx or a 429 included, is asked nothing more,
     * as with every request.
     */
    private Optional<Found> distOfVersion(final Mirrors.Mirror mirror, final NpmFile.Tarball tarball)
            throws IOException {
        try (var answer = mirror.get(tarball.upstreamPath(), "application/json", this.largestFile)) {
            return answer.status() == 200 && !answer.compressed()
                    ? Dist.ofVersion(answer.body(), tarball.version()).map(said -> new Found(said, answer.fromOrigin()))
                    : Optional.empty();
        }
    }

    /** Those of {@code integrity}; the {@code shasum} only if that gives none. */
    @SuppressWarnings("PMD.PreserveStackTrace") // its text can quote the document
    private static Set<Digest> digests(final Mirrors.Mirror mirror, final Dist dist) throws UntrustedContentException {
        try {
            final var strong = dist.integrity().map(Digest::parseSri).orElseGet(Set::of);
            return strong.isEmpty()
                    ? dist.shasum().map(hex -> Set.of(new Digest(DigestAlgorithm.SHA1, hex))).orElseGet(Set::of)
                    : strong;
        } catch (final IllegalArgumentException e) {
            throw new UntrustedContentException(mirror.host() + ": an unreadable digest");
        }
    }

    /** Whether it may be fetched is for the client to decide. */
    @SuppressWarnings("PMD.PreserveStackTrace") // its text quotes the link
    private static URI url(final Mirrors.Mirror mirror, final Dist dist) throws IOException {
        final var link = dist.tarball().orElseThrow(() -> new IOException(mirror.host() + ": no link to the tarball"));
        try {
            return URI.create(link);
        } catch (final IllegalArgumentException e) {
            throw new IOException(mirror.host() + ": an unreadable link to the tarball");
        }
    }

    @Override
    public void close() throws IOException {
        this.mirrors.close();
    }
}
