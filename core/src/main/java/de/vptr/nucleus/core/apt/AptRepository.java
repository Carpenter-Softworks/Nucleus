package de.vptr.nucleus.core.apt;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.Adapter;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.parse.PackagesReader;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;
import de.vptr.nucleus.core.upstream.UpstreamClient;

/**
 * One apt repository of the configuration: how each of its files is cached and fetched, and what a {@code Packages}
 * index says of its packages. Safe for concurrent use.
 *
 * <p>
 * The {@code InRelease} of a suite is content that can change, which nothing vouches for. It is read whole and checked
 * to be a clearsigned list, so that a web page does not replace one. An index is cached by its hash and checked against
 * it. A package is checked against the digests that are on record for it; without one it is content that can change,
 * kept for the repository's freshness under a key of its own (ADR-38).
 */
public final class AptRepository extends Adapter {

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    /** As many bytes as tell what {@link PackagesReader} reads. */
    private static final int START = 6;

    /** Makes the response of an answer that holds content, and may close it by throwing. */
    @FunctionalInterface
    private interface Handing {
        UpstreamResponse on(UpstreamAnswer answer) throws IOException;
    }

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param largestFile
     *            the most bytes a package or an index may hold; an {@code InRelease} may also hold no more than
     *            {@link UpstreamClient#SMALL_BODY}
     * @param bodyTime
     *            as for {@link Mirrors}
     */
    public AptRepository(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime) throws GeneralSecurityException, IOException {
        super(repository, largestFile, listener, bodyTime);
    }

    /** What the {@code InRelease} is cached under. It can change, as often as the repository's freshness says. */
    public Resource resource(final AptFile.Release release) {
        return this.changing(release.path());
    }

    /** What an index is cached under. It never changes and needs the digest of its path. */
    public Resource resource(final AptFile.HashedIndex index) {
        return this.lasting(index.path());
    }

    /** What a package with a digest on record is cached under. It never changes. */
    public Resource resource(final AptFile.Deb deb) {
        return this.lasting(deb.path());
    }

    /**
     * What a package without a digest on record is cached under: a key of its own, so that it never stands for the
     * checked one and claims no first use.
     */
    public Resource unverified(final AptFile.Deb deb) {
        return this.changing(deb.unverifiedPath());
    }

    /** Where a fill gets the {@code InRelease} from: the first mirror that answers. */
    public ContentSource source(final AptFile.Release release) {
        return () -> this.ask(mirror -> this.release(mirror, release));
    }

    /**
     * Where a fill gets the index from: the first mirror that answers. One that may list packages declares no length,
     * so that nobody reads it before it is whole, and one in a compression that is not read is not found.
     */
    public ContentSource source(final AptFile.HashedIndex index) {
        return () -> this.ask(mirror -> this.passedOn(mirror, index.path(), answer -> {
            final var body = index.mayListPackages() ? readable(mirror, answer.body()) : answer.body();
            return new UpstreamResponse(body, index.mayListPackages() ? OptionalLong.empty() : answer.length(),
                    answer.contentType(), Set.of(index.digest()));
        }));
    }

    /**
     * Where a fill gets an index from by its name, with what the {@code InRelease} says of it. Another declared length
     * than that says that the upstream has moved on, which is no security event, unlike another hash. A
     * {@code Packages} declares no length, as by its hash.
     */
    public ContentSource source(final AptFile.NamedIndex index, final SuiteRelease.Listed listed) {
        return () -> this.ask(mirror -> this.passedOn(mirror, index.path(), answer -> {
            final var length = answer.length();
            if (length.isPresent() && length.getAsLong() != listed.size()) {
                throw new IOException(mirror.host() + ": another length than InRelease names, the index has moved on");
            }
            return new UpstreamResponse(answer.body(), index.listsPackages() ? OptionalLong.empty() : length,
                    answer.contentType(), Set.of(listed.sha256()));
        }));
    }

    /**
     * Where a fill gets the package from: the first mirror that answers.
     *
     * @param digests
     *            those on record for it, empty if there is none
     */
    public ContentSource source(final AptFile.Deb deb, final Set<Digest> digests) {
        return () -> this.ask(mirror -> this.passedOn(mirror, deb.upstreamPath(),
                answer -> new UpstreamResponse(answer.body(), answer.length(), answer.contentType(), digests,
                        digests.isEmpty() ? laterMirror(mirror) : Optional.empty())));
    }

    /**
     * The packages that a {@code Packages} index names, by their canonical paths, with their SHA-256. Reads the stream
     * to its end and closes it. Waits while too many others run.
     *
     * @param root
     *            what the index's file names are relative to
     */
    public SortedMap<String, Digest> listed(final String root, final InputStream index) throws IOException {
        return ParsePlaces.run(() -> {
            final var files = new TreeMap<String, Digest>();
            PackagesReader.read(index, (filename, sha256) -> {
                if (SHA256.matcher(sha256).matches()) {
                    AptFile.listed(root, filename)
                            .ifPresent(deb -> files.put(deb.path(), new Digest(DigestAlgorithm.SHA256, sha256)));
                }
            });
            return files;
        });
    }

    private Resource changing(final String path) {
        return new Resource(this.key(path), Optional.of(this.freshness()), Verification.UNVERIFIED);
    }

    private Resource lasting(final String path) {
        return new Resource(this.key(path), Optional.empty(), Verification.VERIFIED);
    }

    /**
     * Reads the {@code InRelease} whole. It declares no length, so that none of it is sent before it is checked and
     * stored.
     */
    private UpstreamResponse release(final Mirrors.Mirror mirror, final AptFile.Release release) throws IOException {
        final byte[] document;
        try (var answer = mirror.get(release.path(), "*/*", Math.min(UpstreamClient.SMALL_BODY, this.largestFile()))) {
            UpstreamResponse.requireContent(mirror, answer);
            document = answer.body().readAllBytes();
        }
        try {
            SuiteRelease.check(document);
        } catch (final IOException e) {
            throw new IOException(mirror.host() + ": not an InRelease that is served", e);
        }
        return new UpstreamResponse(new ByteArrayInputStream(document), OptionalLong.empty(), Optional.of("text/plain"),
                Set.of(), laterMirror(mirror));
    }

    private UpstreamResponse passedOn(final Mirrors.Mirror mirror, final String path, final Handing handing)
            throws IOException {
        final var answer = mirror.get(path, "*/*", this.largestFile());
        try {
            UpstreamResponse.requireContent(mirror, answer);
            return handing.on(answer);
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /** The body with its first bytes looked at, which it still gives. */
    private static InputStream readable(final Mirrors.Mirror mirror, final InputStream body) throws IOException {
        final var content = new PushbackInputStream(body, START);
        final var start = content.readNBytes(START);
        if (!PackagesReader.reads(start)) {
            throw UpstreamResponse.notFound(mirror, "an index in a compression that is not read");
        }
        content.unread(start);
        return content;
    }

    private static Optional<String> laterMirror(final Mirrors.Mirror mirror) {
        return mirror.first() ? Optional.empty() : Optional.of(mirror.host());
    }
}
