package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpResponse;

import de.vptr.nucleus.core.config.Upstream;

/**
 * Which URLs of an upstream may be fetched, and where a redirect leads. A URL is read through {@link URI}'s parts, from
 * which the client takes its destination too, so what is checked is what is connected to.
 */
final class TargetRules {

    private static final int HTTPS_PORT = 443;
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    /**
     * The longest URL that is fetched: the time to resolve a redirect against one can grow with the square of its
     * length, and no interrupt ends it.
     */
    private static final int MAX_URL = 8 * 1024;

    private final String origin;
    private final Set<String> allowed;

    TargetRules(final Upstream upstream) {
        this.origin = hostAndPort(upstream.url());
        // The configuration leaves the default port out.
        this.allowed = Stream
                .concat(Stream.of(this.origin),
                        upstream.allowedHosts().stream()
                                .map(host -> host.matches(".*:\\d+") ? host : host + ":" + HTTPS_PORT))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** The {@code host:port} of a URL with a host, as it is compared and shown. */
    static String hostAndPort(final URI url) {
        return url.getHost().toLowerCase(Locale.ROOT) + ":" + (url.getPort() < 0 ? HTTPS_PORT : url.getPort());
    }

    /**
     * The {@code host:port} of a URL that may be fetched, which has at most {@link #MAX_URL} characters.
     *
     * @throws FetchDeniedException
     *             for any other URL; its message quotes nothing but {@code host:port}
     * @throws IOException
     *             for a URL with a character outside ASCII, which the client would send as another one
     */
    String check(final URI url) throws IOException {
        // First, since the host that the other messages name can be as long as the URL.
        requireShort(url);
        // Without a host that URI can read, the rest of the URL could be anything.
        if (url.getHost() == null) {
            throw new FetchDeniedException("a URL without a host");
        }
        final var host = hostAndPort(url);
        if (!String.valueOf(url.getScheme()).matches("(?i)https")) {
            throw new FetchDeniedException(host + ": not https");
        }
        if (url.getRawUserInfo() != null) {
            throw new FetchDeniedException(host + ": a login in the URL");
        }
        if (!this.allowed.contains(host)) {
            throw new FetchDeniedException(host + ": a host that is not allowed");
        }
        requireAscii(url, host);
        return host;
    }

    private static void requireShort(final URI url) throws FetchDeniedException {
        if (url.toString().length() > MAX_URL) {
            throw new FetchDeniedException("a URL above 8 KiB");
        }
    }

    /** The client would send any other character as another one. */
    private static void requireAscii(final URI url, final String host) throws IOException {
        if (url.toString().chars().anyMatch(c -> c > 0x7F)) {
            throw new IOException(host + ": a URL with a character outside ASCII");
        }
    }

    /** Whether this {@code host:port} is that of the upstream's URL, the only one that may get the login. */
    boolean isOrigin(final String host) {
        return this.origin.equals(host);
    }

    /**
     * Where an answer redirects to, still to be checked. Empty for an answer that is none.
     *
     * @throws IOException
     *             if the answer names several targets, an empty one, or one that is no URI
     */
    @SuppressWarnings("PMD.PreserveStackTrace") // its text quotes the target
    static Optional<URI> redirect(final URI url, final HttpResponse response, final String host) throws IOException {
        final var locations = response.getHeaders(HttpHeaders.LOCATION);
        if (!REDIRECTS.contains(response.getCode()) || locations.length == 0) {
            return Optional.empty();
        }
        final var unreadable = host + ": status " + response.getCode() + " with an unreadable Location";
        final var location = locations[0].getValue();
        if (locations.length > 1 || location.isEmpty()) {
            throw new IOException(unreadable);
        }
        try {
            // URI.resolve follows RFC 2396, which drops the last segment of the path before a bare query.
            return Optional.of(location.startsWith("?") ? new URI(url.toString().split("[?#]", 2)[0] + location)
                    : url.resolve(new URI(location)));
        } catch (final URISyntaxException e) {
            throw new IOException(unreadable);
        }
    }
}
