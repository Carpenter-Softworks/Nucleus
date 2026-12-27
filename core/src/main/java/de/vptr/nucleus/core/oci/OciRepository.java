package de.vptr.nucleus.core.oci;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;

import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.Adapter;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;

/**
 * One OCI repository of the configuration: how each of its files is cached and fetched. Safe for concurrent use.
 *
 * <p>
 * A blob is passed on as it is and checked against the digest of its path.
 */
public final class OciRepository extends Adapter {

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param largestFile
     *            the most bytes a blob may hold
     * @param bodyTime
     *            as for {@link Mirrors}
     */
    public OciRepository(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime) throws GeneralSecurityException, IOException {
        super(repository, largestFile, listener, bodyTime);
    }

    /** What the file is cached under. A blob never changes and needs a digest that proves it. */
    public Resource resource(final OciFile file) {
        final var key = this.key(file.path());
        return switch (file) {
            case OciFile.Blob _ -> new Resource(key, Optional.empty(), Verification.VERIFIED);
        };
    }

    /** Where a fill gets the file from: the first mirror that answers. */
    public ContentSource source(final OciFile file) {
        return () -> this.ask(mirror -> switch (file) {
            case OciFile.Blob blob -> this.blob(mirror, blob);
        });
    }

    private UpstreamResponse blob(final Mirrors.Mirror mirror, final OciFile.Blob blob) throws IOException {
        final var answer = get(mirror, blob, "*/*", this.largestFile());
        try {
            UpstreamResponse.requireContent(mirror, answer);
            return new UpstreamResponse(answer.body(), answer.length(), answer.contentType(), Set.of(blob.digest()));
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /** The one way by which this class asks a registry. */
    private static UpstreamAnswer get(final Mirrors.Mirror mirror, final OciFile file, final String accept,
            final long maxBytes) throws IOException {
        return mirror.get("v2/" + file.path(), accept, maxBytes);
    }
}
