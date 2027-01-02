package de.vptr.nucleus.core.p2;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Upstream;

class LocationsTest {

    private static final String OWN = "https://cache.example.org/own/";
    private static final String OTHER = "https://cache.example.org/other/";

    private static final Repository OWN_REPOSITORY = repository("own", Format.P2, OWN,
            "https://download.example.org/releases/latest/", "https://second.example.net/pub/");

    private static final Locations LOCATIONS =
            new Locations(OWN_REPOSITORY,
                    List.of(repository("npm", Format.NPM, "https://cache.example.org/npm/", "https://npm.example.com/",
                            "https://download.example.org/releases/"),
                            repository("other", Format.P2, OTHER, "https://download.example.org/releases/",
                                    "https://tools.example.com:8443/", "https://escape.example.org/a%20b/"),
                            OWN_REPOSITORY,
                            repository("dash", Format.P2, "https://cache.example.org/dash/",
                                    "https://download.example.org/releases/latest/d/-/"),
                            repository("third", Format.P2, "https://cache.example.org/third/",
                                    "https://download.example.org/", "https://tools.example.com:8443/")));

    private static Repository repository(final String name, final Format format, final String publicUrl,
            final String... upstreams) {
        final var mirrors = Arrays.stream(upstreams).map(URI::create).map(url -> new Upstream(url, Optional.empty(),
                Set.of(), Set.of(), List.of(), List.of(), url.getRawAuthority())).toList();
        return new Repository(name, format, URI.create(publicUrl), Set.of(Repository.ANONYMOUS), mirrors,
                Optional.empty(), new Freshness(Duration.ofMinutes(1), Duration.ofDays(1), true), Set.of(),
                Optional.empty());
    }

    @ParameterizedTest
    @CsvSource({
            // Relative and climbing, from the root and from a nested directory.
            "'', '', ''", "'', ., ''", "'', ./, ''", "'', child, child/", "'', child/, child/", "'', a/b/../c, a/c/",
            "nested/dir/, '', nested/dir/", "nested/dir/, ., nested/dir/", "nested/dir/, .., nested/",
            "nested/dir/, ../.., ''", "nested/dir/, ../sibling, nested/sibling/",
            "nested/dir/, child, nested/dir/child/", "a:b/, child, a:b/child/",
            // Absolute, and with the scheme left out.
            "'', https://download.example.org/releases/latest/a, a/",
            "nested/, https://download.example.org/releases/latest, ''",
            "'', //download.example.org/releases/latest/a, a/",
            // The scheme, default ports and upper case.
            "'', http://download.example.org/releases/latest/a, a/",
            "'', https://download.example.org:443/releases/latest/a, a/",
            "'', http://download.example.org:80/releases/latest/a, a/",
            "'', HTTPS://Download.Example.ORG/releases/latest/a, a/",
            // Another mirror, padding and escapes.
            "'', https://second.example.net/pub/a, a/", "'', ' \t child \n ', child/", "'', %41, A/" })
    void findsLocationBelowOwnRepository(final String directory, final String location, final String path) {
        assertEquals(Optional.of(OWN + path), LOCATIONS.of(directory, location));
    }

    @ParameterizedTest
    @CsvSource({
            // Out of own's first upstream, but not out of another repository's.
            "'', .., other, ''", "nested/, ../../x, other, x/", "'', ../sibling, other, sibling/",
            "'', /releases/x, other, x/", "'', https://tools.example.com:8443/a, other, a/",
            "'', https://escape.example.org/a%20b/c, other, c/",
            // Only the last repository covers these.
            "'', ../.., third, ''", "'', /releases-old/x, third, releases-old/x/" })
    void findsLocationBelowAnotherP2Repository(final String directory, final String location, final String name,
            final String path) {
        assertEquals(Optional.of("https://cache.example.org/" + name + "/" + path), LOCATIONS.of(directory, location));
    }

    /** Own's upstream covers it too, but the segment - is nucleus's own below own's publicUrl. */
    @Test
    void goesOnToTheNextUpstreamThatCanExpressTheLocation() {
        assertEquals(Optional.of("https://cache.example.org/dash/b/"), LOCATIONS.of("", "d/-/b"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Not below an upstream of a p2 repository, hosts and paths that only look alike included.
            "https://npm.example.com/a", "https://download.example.org.evil.net/releases/latest/",
            "https://evildownload.example.org/releases/latest/", "https://second.example.net/pub-old/",
            "https://second.example.net/", "https://escape.example.org/a b/c", "https://escape.example.org/a%2520b/c",
            "../../../../x",
            // Another port.
            "https://download.example.org:80/releases/latest/", "http://download.example.org:443/releases/latest/",
            "https://download.example.org:8443/releases/latest/", "https://tools.example.com/a",
            // What a location must not hold.
            "https://user@download.example.org/releases/latest/", "?query", "child?", "child#fragment", "#",
            // Other schemes and URLs without a host.
            "file:/releases/latest/", "file://download.example.org/releases/latest/",
            "jar:https://download.example.org/releases/latest/a.jar!/", "ftp://download.example.org/releases/latest/",
            "http:child", "https:///releases/latest/", "https://under_score.example.org/",
            // Not a URL.
            "a b", "back\\slash", "//", "%zz",
            // A rest that is no path, or has a segment that nucleus keeps.
            "%2e%2e/x", "a/%2E%2E", "a%2fb", "a;b", "ü", "a%20b", "-", "a/-/b", "%2d/b" })
    void coversNothingElse(final String location) {
        assertEquals(Optional.empty(), LOCATIONS.of("", location));
    }

    @ParameterizedTest
    @CsvSource({ "child, download.example.org", "https://Example.COM:8443/a?b, example.com", "//192.0.2.1/a, 192.0.2.1",
            "file://server.example.org/a, server.example.org" })
    void namesHost(final String location, final String host) {
        assertEquals(Optional.of(host), LOCATIONS.host("nested/", location));
        assertEquals(OWN + "-/outside/" + host + "/", LOCATIONS.outside("nested/", location));
    }

    @ParameterizedTest
    @ValueSource(strings = { "a b", "file:/a", "urn:a", "https://[::1]/a", "https://under_score.example.org/",
            "https://ü.example.org/", "https://%41.example.org/" })
    void namesNoHost(final String location) {
        assertEquals(Optional.empty(), LOCATIONS.host("", location));
        assertEquals(OWN + "-/outside/no-host/", LOCATIONS.outside("", location));
    }

    @Test
    void namesNoHostLongerThanDnsAllows() {
        final var longest = "a".repeat(253);
        assertEquals(Optional.of(longest), LOCATIONS.host("", "https://" + longest + "/"));
        assertEquals(Optional.empty(), LOCATIONS.host("", "https://a" + longest + "/"));
    }

    /** The longest one climbs back, since a path above 1000 characters is never covered. */
    @Test
    void resolvesNoLocationAboveTheLimit() {
        final var longest = "a/../".repeat(1638) + "xy";
        assertEquals(8192, longest.length());
        assertEquals(Optional.of(OWN + "nested/xy/"), LOCATIONS.of("nested/", longest));
        assertEquals(Optional.of(OWN + "nested/xy/"), LOCATIONS.of("nested/", " \n" + longest + " "));
        assertEquals(Optional.empty(), LOCATIONS.of("nested/", longest + "z"));
    }

    @Test
    void namesNoHostForLocationAboveTheLimit() {
        final var host = "https://elsewhere.example.com/";
        final var longest = host + "a".repeat(8192 - host.length());
        assertEquals(Optional.of("elsewhere.example.com"), LOCATIONS.host("", longest));
        assertEquals(Optional.empty(), LOCATIONS.host("", longest + "a"));
        assertEquals(OWN + "-/outside/no-host/", LOCATIONS.outside("", longest + "a"));
    }

    @Test
    void resolvesAgainstDirectoryForHost() {
        assertEquals(Optional.of("download.example.org"), LOCATIONS.host("a:b/", "../.."));
    }
}
