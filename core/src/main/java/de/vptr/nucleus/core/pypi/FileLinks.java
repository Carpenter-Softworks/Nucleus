package de.vptr.nucleus.core.pypi;

import java.net.URI;
import java.util.Optional;

import de.vptr.nucleus.core.http.RequestPath;

/**
 * The link that the JSON page of nucleus names for a file: {@code <project>/<filename>}, or, for a file that the
 * upstream's page links below {@code artifactBaseUrl}, the second spelling of {@link PypiFile} with its path there. It
 * is made for one page. The HTML page does not use this class, since uv asks for JSON.
 */
final class FileLinks {

    private final URI publicUrl;
    private final Optional<URI> artifactBaseUrl;
    /** What a relative link is resolved against, instead of the page's URL. */
    private final URI directory;
    private final String project;

    /**
     * For one page.
     *
     * @param publicUrl
     *            of the repository, ending in a slash
     * @param artifactBaseUrl
     *            of the repository, ending in a slash
     * @param page
     *            the URL that answered the page
     * @param project
     *            the normalised name that was requested
     */
    FileLinks(final URI publicUrl, final Optional<URI> artifactBaseUrl, final URI page, final String project) {
        this.publicUrl = publicUrl;
        this.artifactBaseUrl = artifactBaseUrl;
        // Once: each link would normalise the page's URL anew, in time that can grow with the square of its length.
        this.directory = page.resolve(".");
        this.project = project;
    }

    /** Where a client gets the file of this entry from nucleus. */
    String link(final FileEntry file) {
        final var distribution = new PypiFile.Distribution(this.project, file.filename());
        return this.artifactBaseUrl.flatMap(base -> this.proxied(base.toString(), distribution, file))
                .orElseGet(() -> distribution.link(this.publicUrl));
    }

    /** The second spelling, if the entry's link lies below the base and that spelling asks for this file. */
    private Optional<String> proxied(final String base, final PypiFile.Distribution distribution,
            final FileEntry file) {
        return file.link(this.directory).map(URI::toString).filter(url -> url.startsWith(base))
                .map(url -> PypiFile.Distribution.PROXIED + url.substring(base.length()))
                .filter(path -> this.leadsTo(path, distribution)).map(path -> this.publicUrl + path);
    }

    /**
     * Whether a request for this path below {@code publicUrl}, as it is written, asks for this file. It is checked with
     * {@code .metadata} after it, the longer of the two paths that uv asks for: if that one is accepted, the file's is
     * too.
     */
    private boolean leadsTo(final String path, final PypiFile.Distribution distribution) {
        final var root = this.publicUrl.getRawPath();
        final var metadata = new PypiFile.Metadata(distribution.project(), distribution.filename());
        return RequestPath.canonical(root + path + PypiFile.Metadata.SUFFIX)
                .flatMap(requested -> PypiFile.of(requested.substring(root.length()), "")).filter(metadata::equals)
                .isPresent();
    }
}
