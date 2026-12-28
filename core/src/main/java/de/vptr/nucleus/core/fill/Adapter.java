package de.vptr.nucleus.core.fill;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.MirrorHealth;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;

/**
 * What the adapter of every format holds of its repository: the mirrors that it asks, what their content is cached
 * under, and the repository's limits. Closing it closes the mirrors' clients.
 */
public abstract class Adapter implements Closeable {

    private final String name;
    private final Freshness freshness;
    private final long largestFile;
    private final Mirrors mirrors;

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param largestFile
     *            the most bytes a file of the repository may hold
     * @param bodyTime
     *            as for {@link Mirrors}
     */
    protected Adapter(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime) throws GeneralSecurityException, IOException {
        // Before super(): a failure here leaves no half-built object behind for a finalizer.
        this.name = repository.name();
        this.freshness = repository.freshness();
        this.largestFile = largestFile;
        this.mirrors = new Mirrors(repository.upstreams(), listener, bodyTime);
        super();
    }

    /** What the content at this canonical path is cached under. */
    protected final ResourceKey key(final String path) {
        return new ResourceKey(this.name, this.mirrors.identity(), path);
    }

    /** How long content of the repository that can change is served without asking again. */
    protected final Freshness freshness() {
        return this.freshness;
    }

    /** The most bytes a file of the repository may hold. */
    protected final long largestFile() {
        return this.largestFile;
    }

    /** Puts the question to the mirrors in order, as {@link Mirrors#ask} does. */
    protected final <T> T ask(final Mirrors.Question<T> question) throws IOException {
        return this.mirrors.ask(question);
    }

    /**
     * What content of the repository is cached under, as {@link Mirrors#identity} gives it. It is for looking into the
     * index and is never shown.
     */
    public final String upstream() {
        return this.mirrors.identity();
    }

    /** The health of the repository's mirrors, as {@link Mirrors#health} does. */
    public final List<MirrorHealth> health() {
        return this.mirrors.health();
    }

    /** The host of a later mirror than the first, for {@link UpstreamResponse#laterMirror}, else empty. */
    protected static Optional<String> laterMirror(final Mirrors.Mirror mirror) {
        return mirror.first() ? Optional.empty() : Optional.of(mirror.host());
    }

    /**
     * A file that a document of the mirror links, advertised with the digests that the document names. The arguments of
     * the request are those of {@link Mirrors.Mirror#get(URI, String, long, boolean)}; {@code fromOrigin} says whether
     * the mirror's own host sent the document.
     */
    protected final UpstreamResponse download(final Mirrors.Mirror mirror, final URI url, final boolean fromOrigin,
            final Set<Digest> digests) throws IOException {
        final var answer = mirror.get(url, "*/*", this.largestFile, fromOrigin);
        try {
            UpstreamResponse.requireContent(mirror, answer);
            return new UpstreamResponse(answer.body(), answer.length(), answer.contentType(), digests);
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /** Closes every mirror's client, with the answers that are still open. */
    @Override
    public final void close() throws IOException {
        this.mirrors.close();
    }
}
