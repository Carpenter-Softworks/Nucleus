package de.vptr.nucleus.core.oci;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.Adapter;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;
import de.vptr.nucleus.core.upstream.UpstreamClient;

/**
 * One OCI repository of the configuration: how each of its files is cached and fetched. Safe for concurrent use.
 *
 * <p>
 * A blob is passed on byte for byte and checked against the digest of its path. It is refused if a client that takes it
 * for a manifest would use {@code urls} or {@code data} in it, or if that cannot be told, see {@link ManifestDocument}.
 *
 * <p>
 * A manifest is passed on as it is too. It is read whole and checked to be one of a media type that is asked for, a
 * JSON document to its end, which has no member {@code urls} and embeds no content but an empty object and, in an image
 * manifest, the image's configuration, whose SHA-256 goes along for the deny rules. By digest it never changes and is
 * checked against that digest; by tag it is content that can change, kept for the repository's freshness, which nothing
 * vouches for.
 */
public final class OciRepository extends Adapter {

    /** The media types of an image manifest, which can embed its configuration. */
    private static final List<String> IMAGE_TYPES = List.of("application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json");
    /** The media types of a manifest that is served. */
    private static final List<String> MANIFEST_TYPES = List.of("application/vnd.oci.image.index.v1+json",
            IMAGE_TYPES.getFirst(), "application/vnd.docker.distribution.manifest.list.v2+json", IMAGE_TYPES.getLast());
    private static final String ACCEPT = String.join(", ", MANIFEST_TYPES);

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param largestFile
     *            the most bytes a blob may hold; a manifest may also hold no more than
     *            {@link UpstreamClient#SMALL_BODY}
     * @param bodyTime
     *            as for {@link Mirrors}
     */
    public OciRepository(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime) throws GeneralSecurityException, IOException {
        super(repository, largestFile, listener, bodyTime);
    }

    /**
     * What the file is cached under. A blob and a manifest asked for by its digest never change and need a digest that
     * proves them. A manifest asked for by its tag can change and needs none, since a registry's word for it arrives
     * with the content that it would vouch for.
     */
    public Resource resource(final OciFile file) {
        final var key = this.key(file.path());
        return switch (file) {
            case OciFile.Blob _ -> new Resource(key, Optional.empty(), Verification.VERIFIED);
            case OciFile.Manifest manifest ->
                manifest.digest().isPresent() ? new Resource(key, Optional.empty(), Verification.VERIFIED)
                        : new Resource(key, Optional.of(this.freshness()), Verification.UNVERIFIED);
        };
    }

    /** Where a fill gets the file from: the first mirror that answers. */
    public ContentSource source(final OciFile file) {
        return () -> this.ask(mirror -> switch (file) {
            case OciFile.Blob blob -> this.blob(mirror, blob);
            case OciFile.Manifest manifest -> this.manifest(mirror, manifest);
        });
    }

    /**
     * A blob that can begin a manifest declares no length, so that none of it is sent before it is verified. containerd
     * takes up a download where it broke off: it could get the beginning of a manifest from one answer and the rest
     * from another that does not begin like one.
     */
    private UpstreamResponse blob(final Mirrors.Mirror mirror, final OciFile.Blob blob) throws IOException {
        final var answer = get(mirror, blob, "*/*", this.largestFile());
        try {
            UpstreamResponse.requireContent(mirror, answer);
            final var body = new BufferedInputStream(answer.body());
            body.mark(1);
            final var first = body.read();
            body.reset();
            return new UpstreamResponse(ManifestDocument.blob(body),
                    ManifestDocument.canBeginWith(first) ? OptionalLong.empty() : answer.length(), answer.contentType(),
                    Set.of(blob.digest()));
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /**
     * Reads the manifest whole. It declares no length, so that none of it is sent before it is stored. The upstream's
     * {@code Docker-Content-Digest} is not looked at.
     */
    private UpstreamResponse manifest(final Mirrors.Mirror mirror, final OciFile.Manifest manifest) throws IOException {
        final byte[] document;
        final String type;
        try (var answer = get(mirror, manifest, ACCEPT, Math.min(UpstreamClient.SMALL_BODY, this.largestFile()))) {
            UpstreamResponse.requireContent(mirror, answer);
            type = manifestType(mirror, answer.contentType().orElse(""));
            document = answer.body().readAllBytes();
        }
        final Optional<Digest> embedded;
        try {
            embedded = ManifestDocument.check(document, IMAGE_TYPES.contains(type));
        } catch (final IOException e) {
            throw new RefusedContentException(mirror.host() + ": not a manifest that is served", e);
        }
        final var digest = manifest.digest();
        return new UpstreamResponse(new ByteArrayInputStream(document), OptionalLong.empty(), Optional.of(type),
                digest.map(Set::of).orElseGet(Set::of),
                digest.isPresent() || mirror.first() ? Optional.empty() : Optional.of(mirror.host()), embedded);
    }

    /** The served media type that a {@code Content-Type} names, whatever its parameters and case. */
    private static String manifestType(final Mirrors.Mirror mirror, final String contentType) throws IOException {
        final var parameters = contentType.indexOf(';');
        final var essence = (parameters < 0 ? contentType : contentType.substring(0, parameters)).strip();
        return MANIFEST_TYPES.stream().filter(essence::equalsIgnoreCase).findFirst()
                .orElseThrow(() -> new RefusedContentException(mirror.host() + ": not the media type of a manifest"));
    }

    /** The one way by which this class asks a registry. */
    private static UpstreamAnswer get(final Mirrors.Mirror mirror, final OciFile file, final String accept,
            final long maxBytes) throws IOException {
        return mirror.getForScope("repository:" + file.name() + ":pull", "v2/" + file.path(), accept, maxBytes);
    }
}
