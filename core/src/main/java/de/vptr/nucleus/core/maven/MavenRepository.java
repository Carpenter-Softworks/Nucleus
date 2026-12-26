package de.vptr.nucleus.core.maven;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;
import de.vptr.nucleus.core.upstream.UpstreamClient;

/**
 * One Maven repository of the configuration: how each of its files is cached and fetched. Safe for concurrent use.
 *
 * <p>
 * An artifact is checked against the strongest checksum files that the mirror it comes from has. Its checksum files and
 * signatures are passed on as they are, with no digest to check them, after a look at whether they are what their name
 * says.
 *
 * <p>
 * Metadata is content that can change, kept for the repository's freshness. It is read whole, checked to be metadata
 * and against the mirror's {@code .sha1} or {@code .md5}, and passed on as it is. The mirror's checksum files of it are
 * never passed on: its checksum files are answered from the stored metadata.
 */
public final class MavenRepository implements Closeable {

    /** The most that a checksum file or a signature may hold. */
    private static final int MAX_SIDECAR = 64 * 1024;
    /**
     * The most that metadata may hold; the largest measured on Maven Central on 2026-12-26 had 66 KB. No more than a
     * small body, which gets a minute: metadata is read whole before the fill can watch it.
     */
    private static final int MAX_METADATA = UpstreamClient.SMALL_BODY;
    /**
     * The strongest first. The two strong ones are asked for at once: Maven Central mostly has neither, and takes about
     * ten times as long to say so as to send a file.
     */
    private static final List<List<DigestAlgorithm>> CHECKSUMS =
            List.of(List.of(DigestAlgorithm.SHA512, DigestAlgorithm.SHA256), List.of(DigestAlgorithm.SHA1),
                    List.of(DigestAlgorithm.MD5));
    /** Not the strong ones: no client asks for them, so a repository can serve wrong ones and nobody notices. */
    private static final List<List<DigestAlgorithm>> METADATA_CHECKSUMS =
            List.of(List.of(DigestAlgorithm.SHA1), List.of(DigestAlgorithm.MD5));

    /** A hundred years: as long as a checksum file or signature of an artifact is stored, it is not asked for again. */
    private static final Optional<Freshness> UNTIL_EVICTED =
            Optional.of(new Freshness(Duration.ofDays(36_500), Duration.ZERO, false));

    private static final Pattern IDENTITY = Pattern.compile("identity", Pattern.CASE_INSENSITIVE);

    /** What came of asking for a checksum file: the checksum, empty if none is offered, or the failure. */
    @FunctionalInterface
    private interface Reply {
        Optional<Digest> get() throws IOException;
    }

    private final String name;
    private final long largestFile;
    private final Mirrors mirrors;
    private final Freshness freshness;

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param largestFile
     *            the most bytes an artifact may hold
     * @param bodyTime
     *            as for {@link Mirrors}; a checksum file, a signature or metadata gets a minute, since it may hold 1
     *            MiB at most
     */
    public MavenRepository(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime) throws GeneralSecurityException, IOException {
        this.name = repository.name();
        this.largestFile = largestFile;
        this.freshness = repository.freshness();
        this.mirrors = new Mirrors(repository.upstreams(), listener, bodyTime);
    }

    /**
     * What the file is cached under. An artifact needs at least a weak checksum; checksum files and signatures of
     * artifacts need none. Neither changes, so both stay cached until they are evicted. But only an artifact is
     * immutable to the store, which records its first use: two honest mirrors can write the same checksum differently.
     * Metadata can change and needs at least a weak checksum. A checksum file of metadata gives the metadata's own
     * resource, from which it is computed.
     */
    public Resource resource(final MavenFile file) {
        final var key = new ResourceKey(this.name, this.mirrors.identity(), file.contentPath());
        if (file.metadata()) {
            return new Resource(key, Optional.of(this.freshness), Verification.CORRUPTION_CHECKED);
        }
        return artifact(file) ? new Resource(key, Optional.empty(), Verification.CORRUPTION_CHECKED)
                : new Resource(key, UNTIL_EVICTED, Verification.UNVERIFIED);
    }

    /**
     * Where a fill gets the content of {@link #resource} from: the first mirror that answers. An artifact or metadata
     * that has no readable checksum file there is advertised without a digest, which the store refuses for it. For a
     * checksum file of metadata, this is the source of the metadata.
     */
    public ContentSource source(final MavenFile file) {
        return () -> this.mirrors
                .ask(mirror -> file.metadata() ? metadata(mirror, file.contentPath()) : this.fetch(mirror, file));
    }

    private static boolean artifact(final MavenFile file) {
        return file.checksum().isEmpty() && !file.signature();
    }

    private UpstreamResponse fetch(final Mirrors.Mirror mirror, final MavenFile file) throws IOException {
        final var artifact = artifact(file);
        final var answer = mirror.get(file.path(), "*/*", artifact ? this.largestFile : MAX_SIDECAR);
        try {
            requireContent(mirror, answer);
            return artifact ? new UpstreamResponse(answer.body(), answer.length(), contentType(answer),
                    checksumOf(mirror, file.path(), CHECKSUMS)) : sidecar(mirror, file, answer);
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /**
     * Reads the metadata whole before anything else is asked for. It declares no length, so that none of it is sent
     * before it is verified.
     */
    private static UpstreamResponse metadata(final Mirrors.Mirror mirror, final String path) throws IOException {
        final byte[] document;
        final Optional<String> type;
        try (var answer = mirror.get(path, "*/*", MAX_METADATA)) {
            requireContent(mirror, answer);
            document = answer.body().readAllBytes();
            type = contentType(answer);
        }
        requireMetadata(mirror, document);
        return new UpstreamResponse(new ByteArrayInputStream(document), OptionalLong.empty(), type,
                checksumOf(mirror, path, METADATA_CHECKSUMS),
                mirror.first() ? Optional.empty() : Optional.of(mirror.host()));
    }

    /** Refuses what is not one whole XML document with the root {@code metadata}, such as a web page. */
    private static void requireMetadata(final Mirrors.Mirror mirror, final byte[] document) throws IOException {
        final var failure = mirror.host() + ": not the metadata that was asked for";
        final String root;
        try {
            root = Parsers.xml(document, reader -> {
                reader.nextTag();
                return reader.getLocalName();
            });
        } catch (final RefusedDocumentException e) {
            throw new IOException(failure, e);
        }
        if (!"metadata".equals(root)) {
            throw new IOException(failure);
        }
    }

    private static void requireContent(final Mirrors.Mirror mirror, final UpstreamAnswer answer) throws IOException {
        final var status = answer.status();
        final var failure = mirror.host() + ": status " + status;
        if (status == 404 || status == 410) {
            throw mirror.first() ? FillException.notFound(failure) : FillException.notFoundAtFallback(failure);
        }
        if (status != 200) {
            throw new IOException(failure);
        }
        if (compressed(answer)) {
            throw new IOException(failure + " with a Content-Encoding, although none was asked for");
        }
    }

    private static boolean compressed(final UpstreamAnswer answer) {
        return !IDENTITY.matcher(answer.headers().getOrDefault("content-encoding", "identity")).matches();
    }

    private static Optional<String> contentType(final UpstreamAnswer answer) {
        return Optional.ofNullable(answer.headers().get("content-type"));
    }

    /**
     * The strongest checksums that the mirror has for the file, of the algorithms in the order given; none if it has no
     * readable checksum file. Of the algorithms named together it is every one there is: for an artifact's SHA-512 and
     * SHA-256, it has to match both, and the store's deny rules know SHA-256 only. A failure to fetch one is thrown,
     * never answered with a weaker checksum: it may be the mirror's, which then is left. Beside a stronger one that was
     * read it does not matter.
     */
    private static Set<Digest> checksumOf(final Mirrors.Mirror mirror, final String path,
            final List<List<DigestAlgorithm>> strongestFirst) throws IOException {
        final var digests = new HashSet<Digest>();
        for (final var algorithms : strongestFirst) {
            for (final var reply : ask(mirror, path, algorithms)) {
                try {
                    reply.get().ifPresent(digests::add);
                } catch (final IOException e) {
                    if (digests.isEmpty()) {
                        throw e;
                    }
                }
            }
            if (!digests.isEmpty()) {
                break;
            }
        }
        return digests;
    }

    /**
     * Asks for these checksum files at once, and returns when all have been answered, in the order given. A defect in
     * one of the requests is thrown as the cause of a {@link CompletionException}.
     */
    private static List<Reply> ask(final Mirrors.Mirror mirror, final String path,
            final List<DigestAlgorithm> algorithms) {
        final List<CompletableFuture<Reply>> replies;
        // Closing it waits for them.
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            replies = algorithms.stream()
                    .map(algorithm -> CompletableFuture.supplyAsync(() -> reply(mirror, path, algorithm), threads))
                    .toList();
        }
        return replies.stream().map(CompletableFuture::join).toList();
    }

    private static Reply reply(final Mirrors.Mirror mirror, final String path, final DigestAlgorithm algorithm) {
        try {
            final var digest = offered(mirror, path, algorithm);
            return () -> digest;
        } catch (final IOException e) {
            return () -> {
                throw e;
            };
        }
    }

    /** What the file's checksum file of this algorithm says, empty if there is none that can be read. */
    private static Optional<Digest> offered(final Mirrors.Mirror mirror, final String path,
            final DigestAlgorithm algorithm) throws IOException {
        // The body of a status other than 200 is empty, which is no checksum.
        try (var answer = mirror.get(path + "." + algorithm.label(), "*/*", MAX_SIDECAR)) {
            return compressed(answer) ? Optional.empty()
                    : Digest.parseChecksumFile(algorithm, text(answer.body().readAllBytes()));
        }
    }

    /** Any bytes can be read this way; what is looked for is ASCII. */
    private static String text(final byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    /**
     * Reads a checksum file or signature whole and checks that it is one: a wrong one would be served until it is
     * evicted.
     */
    private static UpstreamResponse sidecar(final Mirrors.Mirror mirror, final MavenFile file,
            final UpstreamAnswer answer) throws IOException {
        final var bytes = answer.body().readAllBytes();
        answer.close();
        final var content = text(bytes);
        final var expected = file.checksum().map(algorithm -> Digest.parseChecksumFile(algorithm, content).isPresent())
                .orElseGet(() -> content.contains("-----BEGIN PGP "));
        if (!expected) {
            throw new IOException(mirror.host() + ": not the " + (file.signature() ? "signature" : "checksum file")
                    + " that was asked for");
        }
        return new UpstreamResponse(new ByteArrayInputStream(bytes), OptionalLong.of(bytes.length), contentType(answer),
                Set.of());
    }

    @Override
    public void close() throws IOException {
        this.mirrors.close();
    }
}
