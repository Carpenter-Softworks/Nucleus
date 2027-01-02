package de.vptr.nucleus.core.pypi;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.Adapter;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.parse.RewrittenJson;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.RefusalListener;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;

/**
 * One PyPI repository of the configuration: how each of its files is cached and fetched. Safe for concurrent use.
 *
 * <p>
 * Every upstream is asked for the JSON page of a project alone. A page is passed on with its links replaced by those of
 * this repository, as JSON or as the HTML that nucleus writes from it. A distribution file and its metadata are fetched
 * from the link that the mirror's page names, and checked against the digests named there. A page that was read stays
 * in memory for a minute, and files are looked up in it, unless it is too large for that (see {@link RecentPages}).
 */
public final class PypiRepository extends Adapter {

    /** The type of the JSON page, with any parameters. */
    private static final Pattern JSON_PAGE =
            Pattern.compile(Pattern.quote(PypiFile.JSON_TYPE) + "\\s*+(?:;.*|)", Pattern.CASE_INSENSITIVE);

    private final URI publicUrl;
    private final Optional<URI> artifactBaseUrl;
    private final RecentPages recent;
    private final ParsePlaces places;

    /** What a page says of a file, the URL that answered it, and whether the mirror's own host sent it. */
    private record Listed(FileEntry file, URI page, boolean fromOrigin) {
    }

    /**
     * Takes about 0.1 s, see {@link Mirrors}.
     *
     * @param largestFile
     *            the most bytes a distribution file or a page may hold, as the upstream sends it and as nucleus stores
     *            it
     * @param bodyTime
     *            as for {@link Mirrors}
     * @param places
     *            where a look-up in a kept page waits
     * @param pageMemory
     *            the most bytes of pages that are kept in memory. A larger page is not kept, nor one above 16 MiB
     */
    public PypiRepository(final Repository repository, final long largestFile, final RefusalListener listener,
            final Duration bodyTime, final ParsePlaces places, final long pageMemory)
            throws GeneralSecurityException, IOException {
        super(repository, largestFile, listener, bodyTime);
        this.places = places;
        this.recent = new RecentPages(pageMemory, System::nanoTime);
        this.publicUrl = repository.publicUrl();
        this.artifactBaseUrl = repository.artifactBaseUrl();
    }

    /**
     * What the file is cached under. A page can change and needs no digest, since an index names none for it. A
     * distribution file and its metadata never change and need at least a weak one.
     */
    public Resource resource(final PypiFile file) {
        final var key = this.key(file.path());
        final var unchanging = new Resource(key, Optional.empty(), Verification.CORRUPTION_CHECKED);
        return switch (file) {
            case PypiFile.Page _ -> new Resource(key, Optional.of(this.freshness()), Verification.UNVERIFIED);
            case PypiFile.Distribution _ -> unchanging;
            case PypiFile.Metadata _ -> unchanging;
        };
    }

    /**
     * Where a fill gets the file from: the first mirror that answers, which is asked for everything about it. A
     * distribution file whose page names no digest that nucleus can use is refused before the download. Metadata
     * without one is reported as not found.
     */
    public ContentSource source(final PypiFile file) {
        return () -> this.ask(mirror -> switch (file) {
            case PypiFile.Page page -> this.page(mirror, page);
            case PypiFile.Distribution distribution -> this.distribution(mirror, distribution);
            case PypiFile.Metadata metadata -> this.metadata(mirror, metadata);
        });
    }

    /** The page, rewritten or written anew while it is read, which leaves its length and digest unknown. */
    private UpstreamResponse page(final Mirrors.Mirror mirror, final PypiFile.Page page) throws IOException {
        final var began = this.recent.now();
        final var answer = this.get(mirror, page);
        try {
            requirePage(mirror, answer);
            final var upstream = this.recent.keeping(mirror, page.project(), began, answer);
            final var links = new FileLinks(this.publicUrl, this.artifactBaseUrl, answer.url(), page.project());
            final InputStream body = page.json() ? new RewrittenJson(upstream, this.largestFile(), new PageLinks(links))
                    : new HtmlPage(upstream, this.largestFile(), this.publicUrl, page.project());
            return new UpstreamResponse(body, OptionalLong.empty(), Optional.of(page.contentType()), Set.of(),
                    laterMirror(mirror));
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    private UpstreamResponse distribution(final Mirrors.Mirror mirror, final PypiFile.Distribution file)
            throws IOException {
        final var listed = this.listed(mirror, file, file.filename());
        if (listed.file().digests().isEmpty()) {
            throw new UntrustedContentException(mirror.host() + ": no digest of the file that can be checked");
        }
        return this.download(mirror, link(mirror, listed, ""), listed.fromOrigin(), listed.file().digests());
    }

    private UpstreamResponse metadata(final Mirrors.Mirror mirror, final PypiFile.Metadata metadata)
            throws IOException {
        final var listed = this.listed(mirror, metadata, metadata.filename());
        final var digests = listed.file().metadataDigests();
        if (digests.isEmpty()) {
            throw UpstreamResponse.notFound(mirror, "no metadata with a known digest");
        }
        return this.download(mirror, link(mirror, listed, ".metadata"), listed.fromOrigin(), digests);
    }

    /** The project's page at the mirror, whatever representation the client asked for. */
    private UpstreamAnswer get(final Mirrors.Mirror mirror, final PypiFile file) throws IOException {
        return mirror.get(file.upstreamPath(), PypiFile.JSON_TYPE, this.largestFile());
    }

    /** {@link #get}, with {@link #requirePage}; closes an answer that it refuses. */
    private UpstreamAnswer requestPage(final Mirrors.Mirror mirror, final PypiFile file) throws IOException {
        final var answer = this.get(mirror, file);
        try {
            requirePage(mirror, answer);
            return answer;
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /** As {@link UpstreamResponse#requireContent}, and refuses what is not said to be a JSON page. */
    private static void requirePage(final Mirrors.Mirror mirror, final UpstreamAnswer answer) throws IOException {
        UpstreamResponse.requireContent(mirror, answer);
        if (!JSON_PAGE.matcher(answer.contentType().orElse("")).matches()) {
            throw new RefusedContentException(mirror.host() + ": no JSON page");
        }
    }

    /**
     * What the page says of the file: a page of the last minute, else one that is read to its end now and closed before
     * anything else is asked for.
     */
    private Listed listed(final Mirrors.Mirror mirror, final PypiFile file, final String filename) throws IOException {
        final var held = this.recent.get(mirror, file.project(), () -> this.requestPage(mirror, file));
        if (held.isPresent()) {
            final var page = held.get();
            // Parsing alone: no upstream is asked or waited for while the place is held.
            return this.places.run(() -> find(mirror, filename, page.open(), page.url(), page.fromOrigin()));
        }
        try (var answer = this.requestPage(mirror, file)) {
            return find(mirror, filename, answer.body(), answer.url(), answer.fromOrigin());
        }
    }

    private static Listed find(final Mirrors.Mirror mirror, final String filename, final InputStream page,
            final URI url, final boolean fromOrigin) throws IOException {
        final var entry =
                ProjectPage.find(page, filename).orElseThrow(() -> UpstreamResponse.notFound(mirror, "no such file"));
        return new Listed(entry, url, fromOrigin);
    }

    /**
     * The link of the file, resolved against the page's URL, with the suffix at the end of its path. Whether it may be
     * fetched is for the client to decide.
     */
    private static URI link(final Mirrors.Mirror mirror, final Listed listed, final String suffix) throws IOException {
        final var failure = mirror.host() + ": no link to the file that can be fetched";
        final var url = listed.file().link(listed.page()).orElseThrow(() -> new IOException(failure));
        // Without a path, a suffix would become part of the host.
        if ("".equals(url.getRawPath())) {
            throw new IOException(failure);
        }
        // The suffix goes before a query. Nothing is decoded on the way.
        return URI.create(url.toString().replaceFirst("(?=\\?)|$", suffix));
    }
}
