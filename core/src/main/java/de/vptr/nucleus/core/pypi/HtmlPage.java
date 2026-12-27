package de.vptr.nucleus.core.pypi;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.util.Optional;
import java.util.SequencedSet;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.parse.HtmlWriter;

/**
 * The HTML page of a project, built from the upstream's JSON page. The first read reads the whole JSON page and holds
 * the HTML: {@code project-status} may stand at its end, and only the last {@code files} of a page counts. A page that
 * cannot be read or built gives no byte. Exceptions of the upstream's stream and of the parser leave as they are.
 */
final class HtmlPage extends InputStream {

    private final InputStream page;
    private final long maxBytes;
    private final URI publicUrl;
    private final String project;
    private Optional<InputStream> html = Optional.empty();
    private boolean started;

    /**
     * Reads nothing yet.
     *
     * @param page
     *            the upstream's JSON page
     * @param maxBytes
     *            the most bytes of HTML, of which there are never more than {@link HtmlWriter#MAX_BYTES}
     * @param publicUrl
     *            of the repository, ending in a slash
     * @param project
     *            the normalised name that was requested
     */
    HtmlPage(final InputStream page, final long maxBytes, final URI publicUrl, final String project) {
        this.page = page;
        this.maxBytes = maxBytes;
        this.publicUrl = publicUrl;
        this.project = project;
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        if (this.html.isEmpty()) {
            // The upstream's page is gone after the first attempt: what is left of it must not pass for a page.
            if (this.started) {
                throw new IOException("The page could not be built");
            }
            this.started = true;
            this.html = Optional.of(this.build());
        }
        return this.html.get().read(buffer, offset, length);
    }

    @Override
    public int read() throws IOException {
        final var one = new byte[1];
        return this.read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    /** Closes the upstream's stream, without reading the rest. */
    @Override
    public void close() throws IOException {
        this.page.close();
    }

    private InputStream build() throws IOException {
        final var listing = ProjectPage.read(this.page, () -> new HtmlWriter(this.maxBytes), this::anchor);
        final var files = listing.files().toByteArray();
        final var tail = "  </body>\n</html>\n".getBytes(UTF_8);
        // The head gets what the list and the tail leave, so that one limit holds for all three.
        final var head =
                new HtmlWriter(Math.min(this.maxBytes, HtmlWriter.MAX_BYTES) - files.length - tail.length).markup("""
                        <!DOCTYPE html>
                        <html>
                          <head>
                            <meta name="pypi:repository-version" content="1.4">
                        """);
        meta(head, "pypi:project-status", listing.status());
        meta(head, "pypi:project-status-reason", listing.reason());
        final var title = "Links for " + this.project;
        head.markup("    <title>").text(title).markup("</title>\n  </head>\n  <body>\n    <h1>").text(title)
                .markup("</h1>\n");
        return new SequenceInputStream(
                new SequenceInputStream(new ByteArrayInputStream(head.toByteArray()), new ByteArrayInputStream(files)),
                new ByteArrayInputStream(tail));
    }

    private void anchor(final HtmlWriter html, final FileEntry file) throws IOException {
        final var link = new PypiFile.Distribution(this.project, file.filename()).link(this.publicUrl);
        final var fragment = strongest(file.digests()).map("#"::concat).orElse("");
        html.markup("    <a").attribute("href", link + fragment);
        attribute(html, "data-requires-python", file.requiresPython());
        attribute(html, "data-yanked", file.yanked());
        final var metadata = strongest(file.metadataDigests());
        attribute(html, "data-core-metadata", metadata);
        attribute(html, "data-dist-info-metadata", metadata);
        attribute(html, "data-gpg-sig", file.gpgSig());
        attribute(html, "data-provenance", file.provenance());
        html.markup(">").text(file.filename()).markup("</a><br />\n");
    }

    /** As {@code name=hex}. */
    private static Optional<String> strongest(final SequencedSet<Digest> digests) {
        return digests.isEmpty() ? Optional.empty()
                : Optional.of(digests.getLast().algorithm().label() + "=" + digests.getLast().hex());
    }

    private static void attribute(final HtmlWriter html, final String name, final Optional<String> value)
            throws IOException {
        if (value.isPresent()) {
            html.attribute(name, value.get());
        }
    }

    private static void meta(final HtmlWriter html, final String name, final Optional<String> content)
            throws IOException {
        if (content.isPresent()) {
            html.markup("    <meta").attribute("name", name).attribute("content", content.get()).markup(">\n");
        }
    }
}
