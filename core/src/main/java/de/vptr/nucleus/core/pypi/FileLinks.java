package de.vptr.nucleus.core.pypi;

import java.net.URI;
import java.util.Optional;

/**
 * The link that a page of nucleus names for a file: {@code <project>/<filename>}, or, for a file that the page links
 * below {@code artifactBaseUrl}, the second spelling of {@link PypiFile} with its path there. It is made for one page.
 */
final class FileLinks {

    private final URI publicUrl;
    private final Optional<URI> artifactBaseUrl;
    private final URI page;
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
        this.page = page;
        this.project = project;
    }

    /** A link of the upstream, as it is on the page, resolved against the page's URL; empty if it is no URL. */
    static Optional<URI> resolve(final URI page, final String link) {
        try {
            return Optional.of(page.resolve(URI.create(link)));
        } catch (final IllegalArgumentException _) { // its message quotes the link
            return Optional.empty();
        }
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
        return file.url().flatMap(written -> resolve(this.page, written)).map(url -> url.toString().split("#", 2)[0])
                .filter(url -> url.startsWith(base))
                .map(url -> PypiFile.Distribution.PROXIED + url.substring(base.length()))
                .filter(path -> PypiFile.of(path, "").filter(distribution::equals).isPresent())
                .map(path -> this.publicUrl + path);
    }
}
