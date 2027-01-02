package de.vptr.nucleus.core.p2;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.http.RequestPath;

/**
 * Where the locations that a p2 document names are found through nucleus.
 *
 * <p>
 * The repository's own upstreams come first, then those of the other p2 repositories in the order of the configuration.
 * An address counts as not covered, although its host is configured, if it has another scheme than http or https,
 * another port, a query, a fragment or user info, or if what follows the upstream's path is no canonical path of
 * {@link RequestPath} or has a segment {@code -}. A location above {@link #MAX_LOCATION} characters names nothing.
 */
final class Locations {

    /**
     * The longest location that is resolved, without the space around it: the time to resolve and normalize one grows
     * with the square of its length, and no interrupt ends it.
     */
    private static final int MAX_LOCATION = 8 * 1024;

    private static final Pattern SCHEME = Pattern.compile("(?i)http(s)?+");

    /** A host that can go into a document and a log line as it is, no longer than DNS allows. */
    private static final Pattern HOST = Pattern.compile("[a-z0-9.-]{1,253}+");

    /** What decides which URL covers which: the origin, taken as {@code https}, and a path ending in a slash. */
    private record Place(URI origin, String path) {

        /** Empty for a URL that no upstream can cover. */
        static Optional<Place> of(final URI url) {
            final var scheme = SCHEME.matcher(String.valueOf(url.getScheme()));
            if (!scheme.matches() || url.getHost() == null || hasExtras(url)) {
                return Optional.empty();
            }
            final var defaultPort = scheme.group(1) == null ? 80 : 443;
            final var port = url.getPort() == -1 || url.getPort() == defaultPort ? "" : ":" + url.getPort();
            final var path = url.getRawPath();
            // URI compares hosts without regard to case.
            return Optional.of(
                    new Place(URI.create("https://" + url.getHost() + port), path.endsWith("/") ? path : path + "/"));
        }

        private static boolean hasExtras(final URI url) {
            return url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null;
        }
    }

    /** The place of one upstream, and the address of the repository that it belongs to. */
    private record Root(Place upstream, URI publicUrl) {

        boolean covers(final Place place) {
            return this.upstream.origin().equals(place.origin()) && place.path().startsWith(this.upstream.path());
        }

        /** Empty for a rest that is no canonical path, or that has a segment that nucleus keeps for itself. */
        Optional<String> address(final Place place) {
            return RequestPath.canonical("/" + place.path().substring(this.upstream.path().length()))
                    .filter(path -> !path.contains("/-/")).map(path -> this.publicUrl + path.substring(1));
        }
    }

    private final URI publicUrl;
    /** The first upstream's URL, so that what a location means does not depend on the mirror that answered. */
    private final URI base;
    /** In the order they are tried. */
    private final List<Root> roots;

    /**
     * Prepares the upstreams once, since one document can name thousands of locations.
     *
     * @param own
     *            the repository whose documents are rewritten
     * @param all
     *            the configured repositories, of any format, own included
     */
    Locations(final Repository own, final List<Repository> all) {
        this.publicUrl = own.publicUrl();
        this.base = own.upstreams().getFirst().url();
        this.roots = Stream.concat(Stream.of(own), all.stream().filter(other -> other.format() == Format.P2))
                .flatMap(repository -> repository.upstreams().stream()
                        .map(upstream -> new Root(Place.of(upstream.url()).orElseThrow(), repository.publicUrl())))
                .toList();
    }

    /**
     * The address of the location below the publicUrl of a configured p2 repository, ending in a slash; empty if no
     * upstream of one covers it.
     *
     * @param directory
     *            of the document that names it, below the repository; empty for the root, else ending in a slash
     */
    Optional<String> of(final String directory, final String location) {
        return this.resolve(directory, location).flatMap(Place::of).flatMap(place -> this.roots.stream()
                .filter(root -> root.covers(place)).flatMap(root -> root.address(place).stream()).findFirst());
    }

    /** An address below own's publicUrl that nucleus answers with a 404 and that names the location's host. */
    String outside(final String directory, final String location) {
        return this.publicUrl + "-/outside/" + this.host(directory, location).orElse("no-host") + "/";
    }

    /** The host that the location names, for the log; empty if it names none. */
    Optional<String> host(final String directory, final String location) {
        return this.resolve(directory, location).map(URI::getHost).map(host -> host.toLowerCase(Locale.ROOT))
                .filter(host -> HOST.matcher(host).matches());
    }

    private Optional<URI> resolve(final String directory, final String location) {
        final var stripped = location.strip();
        if (stripped.length() > MAX_LOCATION) {
            return Optional.empty();
        }
        try {
            // The directory is appended, not resolved: a colon in its first segment would read as a scheme.
            return Optional.of(URI.create(this.base + directory).resolve(new URI(stripped)).normalize());
        } catch (final URISyntaxException _) { // its message quotes the location
            return Optional.empty();
        }
    }
}
