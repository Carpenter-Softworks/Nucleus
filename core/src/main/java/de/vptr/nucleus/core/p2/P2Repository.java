package de.vptr.nucleus.core.p2;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.zip.ZipException;

import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.Adapter;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.parse.PackedEntry;
import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.parse.RewrittenXml;
import de.vptr.nucleus.core.parse.UnpackedEntry;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;

/**
 * One p2 repository of the configuration: how each of its files is cached and fetched. Safe for concurrent use.
 *
 * <p>
 * An index is passed on as it is. A document is rewritten so that its readers stay at nucleus, and is always served as
 * a JAR. An artifact is checked against the checksums that the artifacts document of its directory names.
 */
public final class P2Repository extends Adapter {

    /** What was left out of a document, for the log. */
    @FunctionalInterface
    public interface LeftOutListener {

        /**
         * Told while a fill reads the document, which can still be refused then, and by several fills at once. The text
         * quotes nothing of the document but a host.
         */
        void leftOut(ResourceKey document, String what);
    }

    /** The most an index may hold: a few lines. */
    private static final int MAX_INDEX = 64 * 1024;

    /** How many look-ups in artifacts documents run at once. */
    static final int LOOKUPS = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
    /**
     * A look-up parses a whole document, up to about 50 ms of CPU for a large one, on a request's virtual thread.
     * Without a bound, some dozens of them at once keep every carrier thread busy, and no other request gets a turn. It
     * is one for all repositories, since they share the processors.
     */
    private static final Semaphore PLACES = new Semaphore(LOOKUPS, true);

    private final Locations locations;
    private final LeftOutListener leftOut;

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param all
     *            the configured repositories, of any format, this one included
     * @param largestFile
     *            the most bytes an artifact or a document may hold, as the upstream sends it and as nucleus stores it
     * @param bodyTime
     *            as for {@link Mirrors}
     */
    public P2Repository(final Repository repository, final List<Repository> all, final long largestFile,
            final RefusalListener listener, final LeftOutListener leftOut, final Duration bodyTime)
            throws GeneralSecurityException, IOException {
        this.locations = new Locations(repository, all);
        this.leftOut = leftOut;
        super(repository, largestFile, listener, bodyTime);
    }

    /**
     * What the file is cached under. An index and a document can change and need no digest, since none is named for
     * them. An artifact never changes and needs at least a weak one.
     */
    public Resource resource(final P2File file) {
        final var key = this.key(file.path());
        return file instanceof P2File.Artifact ? new Resource(key, Optional.empty(), Verification.CORRUPTION_CHECKED)
                : new Resource(key, Optional.of(this.freshness()), Verification.UNVERIFIED);
    }

    /** Where a fill gets the index from: the first mirror that answers. */
    public ContentSource source(final P2File.Index index) {
        return () -> this.ask(mirror -> passedOn(mirror, index.path(), MAX_INDEX, Set.of(), laterMirror(mirror)));
    }

    /** Where a fill gets the document from: the first mirror that answers, which may have it packed or not. */
    public ContentSource source(final P2File.Metadata metadata) {
        return () -> this.ask(mirror -> this.document(mirror, metadata));
    }

    /**
     * Where a fill gets the artifact from: the first mirror that answers. One for which no checksum is listed is
     * advertised without a digest, which the store refuses for {@link #resource}.
     */
    public ContentSource source(final P2File.Artifact artifact, final ListedArtifact listed) {
        return () -> {
            // An unreadable one is the stored document's fault, so no mirror is asked.
            final var digests = listed.digests();
            return this.ask(
                    mirror -> passedOn(mirror, artifact.upstreamPath(), this.largestFile(), digests, Optional.empty()));
        };
    }

    /**
     * What the stored artifacts document of the artifact's directory says about it; empty if it does not list it. Reads
     * the stream to its end and closes it. Waits while too many others run.
     */
    public Optional<ListedArtifact> listed(final P2File.Artifact artifact, final InputStream artifactsJar)
            throws IOException {
        PLACES.acquireUninterruptibly();
        // Buffered, since the ZIP reader asks for only 512 bytes at a time.
        try (var document = unpacked("The stored artifacts document", new BufferedInputStream(artifactsJar),
                artifact.listing().entry())) {
            return Parsers.xml(document, reader -> ListedArtifact.find(reader, artifact));
        } finally {
            PLACES.release();
        }
    }

    private static Optional<String> laterMirror(final Mirrors.Mirror mirror) {
        return mirror.first() ? Optional.empty() : Optional.of(mirror.host());
    }

    private static UpstreamResponse passedOn(final Mirrors.Mirror mirror, final String path, final long maxBytes,
            final Set<Digest> digests, final Optional<String> laterMirror) throws IOException {
        final var answer = mirror.get(path, "*/*", maxBytes);
        try {
            UpstreamResponse.requireContent(mirror, answer);
            return new UpstreamResponse(answer.body(), answer.length(), answer.contentType(), digests, laterMirror);
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /**
     * The JAR, or where the mirror does not give it the plain XML, rewritten and packed anew while it is read, which
     * leaves its length and digest unknown. The mirror lacks the document only if it says so of both: a login that has
     * expired can hide one of them, and a stored copy would be dropped for that.
     */
    private UpstreamResponse document(final Mirrors.Mirror mirror, final P2File.Metadata metadata) throws IOException {
        final var jar = mirror.get(metadata.path(), "*/*", this.largestFile());
        final var packed = jar.status() == 200;
        if (!packed) {
            jar.close();
        }
        final var answer = packed ? jar : mirror.get(metadata.xmlPath(), "*/*", this.largestFile());
        try {
            UpstreamResponse.requireContent(mirror, isMissing(answer) && !isMissing(jar) ? jar : answer);
            final var document = packed ? unpacked(mirror.host(), answer.body(), metadata.entry()) : answer.body();
            final var key = this.key(metadata.path());
            final var edits =
                    new MetadataEdits(this.locations, metadata.directory(), what -> this.leftOut.leftOut(key, what));
            final var body = new PackedEntry(metadata.entry(), new RewrittenXml(document, edits), this.largestFile());
            return new UpstreamResponse(body, OptionalLong.empty(), Optional.of("application/java-archive"), Set.of(),
                    laterMirror(mirror));
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    private static boolean isMissing(final UpstreamAnswer answer) {
        return answer.status() == 404 || answer.status() == 410;
    }

    /**
     * The entry of a JAR. What the JDK says of a damaged archive can quote it, so it is not passed on.
     *
     * @param damaged
     *            what the message names if the archive is damaged
     */
    private static InputStream unpacked(final String damaged, final InputStream jar, final String entry) {
        return new FilterInputStream(new UnpackedEntry(jar, entry)) {
            @Override
            @SuppressWarnings("PMD.PreserveStackTrace") // its text can quote the archive
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                try {
                    return super.read(buffer, offset, length);
                } catch (final ZipException e) {
                    throw new IOException(damaged + ": a damaged archive");
                }
            }
        };
    }
}
