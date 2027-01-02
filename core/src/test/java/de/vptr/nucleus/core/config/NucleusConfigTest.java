package de.vptr.nucleus.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

class NucleusConfigTest {

    private static final Upstream UPSTREAM = new Upstream(URI.create("https://upstream.example.net/"), Optional.empty(),
            Set.of(), Set.of(), List.of(), List.of(), "upstream.example.net");
    private static final Freshness FRESHNESS = new Freshness(Duration.ZERO, Duration.ZERO, false);
    private static final Store STORE = new Store(Path.of("/var/lib/nucleus"), 1);
    private static final Digest DENIED = new Digest(DigestAlgorithm.SHA256, "ab".repeat(32));
    private static final NucleusConfig CONFIG = config(repository(Format.NPM, "https://npm.example.org/"),
            repository(Format.OCI, "https://oci.example.org:8443/ghcr.io/"));

    @ParameterizedTest
    @CsvSource({ "npm.example.org, true", "NPM.Example.ORG, true", "npm.example.org:443, true",
            "npm.example.org:8443, false", "npm.example.org., false", "npm.example.org:, false", "example.org, false",
            "'npm.example.org, evil.example.com', false", "'', false", "oci.example.org:8443, true",
            "oci.example.org, false", "oci.example.org:443, false", "oci.example.org:8443:443, false" })
    void acceptsOnlyPublicHosts(final String host, final boolean accepted) {
        assertEquals(accepted, CONFIG.acceptsHost(List.of(host)));
    }

    @Test
    void refusesMissingAndRepeatedHost() {
        assertFalse(CONFIG.acceptsHost(List.of()));
        assertFalse(CONFIG.acceptsHost(List.of("npm.example.org", "npm.example.org")));
    }

    @ParameterizedTest
    @CsvSource({ "ui.example.org, ui.example.org, true", "ui.example.org, UI.Example.ORG:443, true",
            "ui.example.org, ui.example.org:8443, false", "ui.example.org, npm.example.org, false",
            "ui.example.org:8443, ui.example.org:8443, true", "ui.example.org:8443, ui.example.org, false",
            "ui.example.org:8443, ui.example.org:443, false", "ui.example.org:8443, ui.example.org:8443:443, false",
            "[::1], [::1]:443, true" })
    void knowsAndAcceptsTheUisHost(final String uiHost, final String host, final boolean ui) {
        final var config = withUi(uiHost);
        assertEquals(ui, config.isUi(List.of(host)));
        assertEquals(ui || CONFIG.acceptsHost(List.of(host)), config.acceptsHost(List.of(host)));
    }

    @Test
    void refusesMissingAndRepeatedHostForTheUi() {
        final var config = withUi("ui.example.org");
        for (final var headers : List.of(List.<String>of(), List.of("ui.example.org", "ui.example.org"))) {
            assertFalse(config.isUi(headers));
            assertFalse(config.acceptsHost(headers));
        }
    }

    @Test
    void hasNoUiHostWithoutUi() {
        assertFalse(CONFIG.isUi(List.of("ui.example.org")));
        assertFalse(CONFIG.acceptsHost(List.of("ui.example.org")));
    }

    /** The loader refuses such a file. */
    @Test
    void tellsTheUiAndRepositoriesApartByPort() {
        final var config = withUi("oci.example.org");
        assertFalse(config.isUi(List.of("oci.example.org:8443")));
        assertTrue(config.isUi(List.of("oci.example.org")));
        assertEquals(Optional.empty(), config.find(List.of("oci.example.org"), "/ghcr.io/x"));
    }

    @ParameterizedTest
    @CsvSource({ "npm.example.org, /, https://npm.example.org/",
            "NPM.example.org:443, /left-pad, https://npm.example.org/", "npm.example.org, /a, https://npm.example.org/",
            "npm.example.org, /ab/c, https://npm.example.org/", "npm.example.org, /a/, https://npm.example.org/a/",
            "npm.example.org, /a/c, https://npm.example.org/a/",
            "npm.example.org, /a/b/c, https://npm.example.org/a/b/",
            "oci.example.org:8443, /v2/ghcr.io/x, https://oci.example.org:8443/ghcr.io/",
            "oci.example.org:8443, /ghcr.io/x, ", "oci.example.org:8443, /v2/x, ",
            "oci.example.org:8443, /v2/ghcr.io, ", "oci.example.org, /v2/ghcr.io/x, ", "evil.example.com, /, ",
            "'', /, " })
    void findsRepositoryWithLongestPath(final String host, final String path, final String publicUrl) {
        final var config = config(repository(Format.NPM, "https://npm.example.org/a/"),
                repository(Format.NPM, "https://npm.example.org/"),
                repository(Format.NPM, "https://npm.example.org/a/b/"),
                repository(Format.OCI, "https://oci.example.org:8443/ghcr.io/"));
        assertEquals(Optional.ofNullable(publicUrl),
                config.find(List.of(host), path).map(repository -> repository.publicUrl().toString()));
    }

    @ParameterizedTest
    @CsvSource({ "/v2/library/alpine/manifests/3, https://oci.example.org/", "/v2/, https://oci.example.org/",
            "/v2/ghcr.io/x, https://oci.example.org/ghcr.io/",
            "/v2/ghcr.io/nested/x, https://oci.example.org/ghcr.io/nested/",
            "/v2/ghcr.io/nestedx, https://oci.example.org/ghcr.io/", "/ghcr.io/x, ", "/, ", "/v2, " })
    void findsOciRepositoryBelowV2(final String path, final String publicUrl) {
        final var config = config(repository(Format.OCI, "https://oci.example.org/ghcr.io/"),
                repository(Format.OCI, "https://oci.example.org/"),
                repository(Format.OCI, "https://oci.example.org/ghcr.io/nested/"));
        assertEquals(Optional.ofNullable(publicUrl),
                config.find(List.of("oci.example.org"), path).map(repository -> repository.publicUrl().toString()));
    }

    @ParameterizedTest
    @CsvSource({ "/v2/ghcr.io/x, https://example.org/ghcr.io/", "/v2/x, https://example.org/",
            "/ghcr.io/x, https://example.org/" })
    void leavesWhatIsNotBelowAnOciRepositoryToTheOthers(final String path, final String publicUrl) {
        final var config = config(repository(Format.MAVEN, "https://example.org/"),
                repository(Format.OCI, "https://example.org/ghcr.io/"));
        assertEquals(Optional.of(publicUrl),
                config.find(List.of("example.org"), path).map(repository -> repository.publicUrl().toString()));
    }

    @ParameterizedTest
    @CsvSource({ "oci.example.org, 2", "OCI.Example.ORG:443, 2", "oci.example.org:8443, 1", "oci.example.org., 0",
            "npm.example.org, 0", "evil.example.com, 0" })
    void findsTheOciRepositoriesOfOneHost(final String host, final int count) {
        final var root = repository(Format.OCI, "https://oci.example.org/");
        final var nested = repository(Format.OCI, "https://oci.example.org/ghcr.io/");
        final var other = repository(Format.OCI, "https://oci.example.org:8443/");
        final var config = config(root, repository(Format.NPM, "https://oci.example.org/npm/"), nested, other,
                repository(Format.NPM, "https://npm.example.org/"));
        final var expected = switch (count) {
            case 2 -> List.of(root, nested);
            case 1 -> List.of(other);
            default -> List.<Repository>of();
        };
        assertEquals(expected, config.ociOn(List.of(host)));
    }

    @Test
    void findsNoOciRepositoryForMissingAndRepeatedHost() {
        assertEquals(List.of(), CONFIG.ociOn(List.of()));
        assertEquals(List.of(), CONFIG.ociOn(List.of("oci.example.org:8443", "oci.example.org:8443")));
    }

    @Test
    void findsNothingForMissingAndRepeatedHost() {
        assertEquals(Optional.empty(), CONFIG.find(List.of(), "/"));
        assertEquals(Optional.empty(), CONFIG.find(List.of("npm.example.org", "npm.example.org"), "/"));
    }

    @ParameterizedTest
    @CsvSource({ "1700, , 100", "1700, 3400, 100", "3400, 1700, 100", "1716, , 100", "16, , 0" })
    void boundsFileByTheSmallerQuota(final long storeQuota, final Long repositoryQuota, final long largest) {
        final var repository = new Repository("name", Format.MAVEN, URI.create("https://maven.example.org/"),
                Set.of(Repository.ANONYMOUS), List.of(UPSTREAM), Optional.ofNullable(repositoryQuota), FRESHNESS,
                Set.of(), Optional.empty());
        final var config = new NucleusConfig(List.of(repository), List.of(), new Store(STORE.directory(), storeQuota),
                Downloads.DEFAULTS, Limits.DEFAULTS, Set.of(), Optional.empty());
        assertEquals(largest, config.largestFile(repository));
    }

    @Test
    void keepsItsOwnLists() {
        final var upstreams = new ArrayList<>(List.of(UPSTREAM));
        final var access = new HashSet<>(Set.of("ci"));
        final var paths = new HashSet<>(Set.of("evil-lib"));
        final var digests = new HashSet<>(Set.of(DENIED));
        final var repositories =
                new ArrayList<>(List.of(new Repository("npm", Format.NPM, URI.create("https://npm.example.org/"),
                        access, upstreams, Optional.empty(), FRESHNESS, paths, Optional.empty())));
        final var token = new AccessToken("ci", new Digest(DigestAlgorithm.SHA256, "ab".repeat(32)), LocalDate.EPOCH);
        final var tokens = new ArrayList<>(List.of(token));
        final var config = new NucleusConfig(repositories, tokens, STORE, Downloads.DEFAULTS, Limits.DEFAULTS, digests,
                Optional.empty());
        access.clear();
        upstreams.clear();
        repositories.clear();
        tokens.clear();
        paths.clear();
        digests.clear();
        assertEquals(Set.of("ci"), config.repositories().getFirst().access());
        assertEquals(List.of(UPSTREAM), config.repositories().getFirst().upstreams());
        assertEquals(List.of(token), config.tokens());
        assertEquals(Set.of("evil-lib"), config.repositories().getFirst().deniedPaths());
        assertEquals(Set.of(DENIED), config.deniedDigests());
    }

    @ParameterizedTest
    @CsvSource({ "anonymous, true", "ci, false", "anonymous ci, false" })
    void isAnonymousOnlyIfAccessSaysSo(final String access, final boolean anonymous) {
        final var repository = new Repository("npm", Format.NPM, URI.create("https://npm.example.org/"),
                Set.of(access.split(" ")), List.of(UPSTREAM), Optional.empty(), FRESHNESS, Set.of(), Optional.empty());
        assertEquals(anonymous, repository.isAnonymous());
    }

    @Test
    void upstreamKeepsItsOwnCollections() {
        final var paths = new HashSet<>(Set.of("/files/"));
        final var hosts = new HashSet<>(Set.of("files.example.org"));
        final var ranges = new ArrayList<>(List.of(AddressRange.parse("10.0.0.0/8")));
        final var authorities = new ArrayList<X509Certificate>();
        final var upstream = new Upstream(UPSTREAM.url(), Optional.empty(), paths, hosts, ranges, authorities,
                "upstream.example.net");
        paths.clear();
        hosts.clear();
        ranges.clear();
        authorities.add(null);
        assertEquals(Set.of("/files/"), upstream.credentialPaths());
        assertEquals(Set.of("files.example.org"), upstream.allowedHosts());
        assertEquals(List.of(AddressRange.parse("10.0.0.0/8")), upstream.privateAddresses());
        assertEquals(List.of(), upstream.authorities());
    }

    private static NucleusConfig config(final Repository... repositories) {
        return new NucleusConfig(List.of(repositories), List.of(), STORE, Downloads.DEFAULTS, Limits.DEFAULTS, Set.of(),
                Optional.empty());
    }

    private static NucleusConfig withUi(final String host) {
        return new NucleusConfig(CONFIG.repositories(), List.of(), STORE, Downloads.DEFAULTS, Limits.DEFAULTS, Set.of(),
                Optional.of(new Ui(URI.create("https://" + host), DENIED)));
    }

    private static Repository repository(final Format format, final String publicUrl) {
        return new Repository("name", format, URI.create(publicUrl), Set.of(Repository.ANONYMOUS), List.of(UPSTREAM),
                Optional.empty(), FRESHNESS, Set.of(), Optional.empty());
    }
}
