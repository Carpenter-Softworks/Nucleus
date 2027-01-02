package de.vptr.nucleus.core.apt;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.Adapter;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.parse.PackagesReader;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.store.ListedDigests;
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

    private static final Pattern SHA256 = Pattern.compile("[0-9A-Fa-f]{64}");
    /** As many bytes as tell what {@link PackagesReader} reads. */
    private static final int START = 6;
    /** How many refused indexes are remembered. The oldest goes first. */
    static final int MAX_REFUSED = 4096;

    /**
     * Why each index that was refused was, by its path, which names the hash of its bytes. The reader is deterministic,
     * so nothing expires. It is not stored, since a later version may read what this one refuses. Guarded by itself.
     */
    private final SequencedMap<String, RefusedDocumentException> refused = new LinkedHashMap<>();
    private final ParsePlaces places;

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
     * @param places
     *            where a {@code Packages} waits to be parsed
     */
    public AptRepository(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime, final ParsePlaces places) throws GeneralSecurityException, IOException {
        super(repository, largestFile, listener, bodyTime);
        this.places = places;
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
     * so that nobody reads it before it is whole. That a mirror does not have it is not remembered.
     */
    public ContentSource source(final AptFile.HashedIndex index) {
        return () -> this.ask(mirror -> this.index(mirror, index.path(),
                answer -> new UpstreamResponse(answer.body(),
                        index.mayListPackages() ? OptionalLong.empty() : answer.length(), answer.contentType(),
                        Set.of(index.digest()))));
    }

    /**
     * Where a fill gets an index from by its name, with what the {@code InRelease} says of it. Another declared length
     * than that says that the upstream has moved on, which is no security event, unlike another hash. No length is
     * declared for a {@code Packages}, nor for what may be read as one once it is asked for by its hash, since that
     * request shares the fill and would hold its place to parse while the content arrives.
     */
    public ContentSource source(final AptFile.NamedIndex index, final SuiteRelease.Listed listed) {
        final var mayBeRead = index.listsPackages() || index.hashed(listed.digest()).mayListPackages();
        return () -> this.ask(mirror -> this.index(mirror, index.path(), answer -> {
            final var length = answer.length();
            if (length.isPresent() && length.getAsLong() != listed.size()) {
                throw new IOException(mirror.host() + ": another length than InRelease names, the index has moved on");
            }
            return new UpstreamResponse(answer.body(), mayBeRead ? OptionalLong.empty() : length, answer.contentType(),
                    Set.of(listed.digest()));
        }));
    }

    /**
     * Where a fill gets the package from: the first mirror that answers.
     *
     * @param digests
     *            those on record for it, empty if there is none; several are alternatives
     */
    public ContentSource source(final AptFile.Deb deb, final Set<Digest> digests) {
        return () -> this.ask(mirror -> this.passedOn(mirror, deb.upstreamPath(),
                answer -> new UpstreamResponse(answer.body(), answer.length(), answer.contentType(), digests,
                        digests.isEmpty() ? laterMirror(mirror) : Optional.empty())));
    }

    /**
     * Puts on record the packages that a {@code Packages} index names, by their canonical paths, with their SHA-256,
     * unless they are on record by now. This waits while too many others parse, so that of the requests for a new index
     * no more than there are places parse it. Nothing is recorded before the content was read to its end without a
     * failure, which proves it.
     *
     * @param content
     *            of the index; a failure to read it must show at its end at the latest. It is left open
     * @return false if the content is in a form that is not read, of which nothing is recorded
     * @throws RefusedDocumentException
     *             if the index cannot be read, again without reading it if it was refused before
     */
    public boolean record(final AptFile.HashedIndex index, final InputStream content, final ListedDigests digests)
            throws IOException {
        final var list = this.resource(index).key();
        return this.places.run(() -> {
            if (digests.isRecorded(list)) {
                return true;
            }
            synchronized (this.refused) {
                final var refusal = this.refused.get(index.path());
                if (refusal != null) {
                    throw refusal;
                }
            }
            // The reader closes its stream, and the content is read on after it.
            final var whole = new PushbackInputStream(content, START) {
                @Override
                public void close() {
                    // Left open.
                }
            };
            final var start = whole.readNBytes(START);
            if (!PackagesReader.reads(start)) {
                return false;
            }
            whole.unread(start);
            final var files = new TreeSet<ListedDigests.Entry>();
            try {
                PackagesReader.read(whole, index.root().length(), (filename, sha256) -> {
                    if (SHA256.matcher(sha256).matches()) {
                        AptFile.listed(index.root(), filename).ifPresent(deb -> files
                                .add(new ListedDigests.Entry(deb.path(), new Digest(DigestAlgorithm.SHA256, sha256))));
                    }
                });
            } catch (final RefusedDocumentException e) {
                // Only what is proven is remembered: other bytes than the hash names say nothing about it.
                content.transferTo(OutputStream.nullOutputStream());
                this.remember(index.path(), e);
                throw e;
            }
            content.transferTo(OutputStream.nullOutputStream());
            digests.record(list, files);
            return true;
        });
    }

    private void remember(final String path, final RefusedDocumentException refusal) {
        synchronized (this.refused) {
            this.refused.put(path, refusal);
            if (this.refused.size() > MAX_REFUSED) {
                this.refused.pollFirstEntry();
            }
        }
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
            throw new RefusedContentException(mirror.host() + ": not an InRelease that is served", e);
        }
        return new UpstreamResponse(new ByteArrayInputStream(document), OptionalLong.empty(), Optional.of("text/plain"),
                Set.of(), laterMirror(mirror));
    }

    /**
     * As {@link #passedOn}, for an index. Asked for by name or by hash, it is one resource but has two paths at the
     * upstream, and after a 404 by hash apt asks by name. So a 404 of one of them must not be remembered, which it is
     * not where it counts as that of a later mirror.
     */
    private UpstreamResponse index(final Mirrors.Mirror mirror, final String path, final Handing handing)
            throws IOException {
        try {
            return this.passedOn(mirror, path, handing);
        } catch (final FillException e) {
            throw (FillException) FillException.notFoundAtFallback(String.valueOf(e.getMessage())).initCause(e);
        }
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
}
