package de.vptr.nucleus.core.apt;

import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.response;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamClient;

/** What an apt repository asks its mirrors for and what it makes of their answers. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AptRepositoryTest {

    private static final Freshness FRESHNESS = new Freshness(Duration.ofMinutes(5), Duration.ofMinutes(1), false);
    private static final String IN_RELEASE = """
            -----BEGIN PGP SIGNED MESSAGE-----
            Hash: SHA256

            Suite: stable
            SHA256:
             %s 1 main/binary-amd64/Packages
            -----BEGIN PGP SIGNATURE-----

            c2lnbmF0dXJl
            -----END PGP SIGNATURE-----
            """.formatted("a".repeat(64));
    private static final AptFile.Release RELEASE = new AptFile.Release("dists/stable/");
    private static final String RELEASE_PATH = "/dists/stable/InRelease";
    private static final String CONTENT = "Package: a";
    private static final Digest DIGEST = Digest.sha256Of(CONTENT.getBytes(ISO_8859_1));
    private static final String BINARY = "dists/stable/main/binary-amd64/";
    private static final AptFile.Deb DEB = (AptFile.Deb) AptFile.of("pool/a_1.0_all.deb").orElseThrow();

    private static AptRepository repository(final long largestFile, final List<Upstream> mirrors)
            throws GeneralSecurityException, IOException {
        return new AptRepository(TestFills.repository(Format.APT, "https://nucleus.example/apt/", FRESHNESS, mirrors),
                largestFile, (host, cause) -> {
                }, Duration.ofMinutes(1));
    }

    private static AptRepository repository(final TestUpstream server) throws GeneralSecurityException, IOException {
        return repository(10_000, server.mirrors());
    }

    private static AptFile.HashedIndex hashed(final String directory) {
        return new AptFile.HashedIndex(directory, DIGEST);
    }

    private static AptFile.NamedIndex named(final String name) {
        return new AptFile.NamedIndex(RELEASE, name);
    }

    private static String text(final UpstreamResponse response) throws IOException {
        return new String(response.body().readAllBytes(), ISO_8859_1);
    }

    private static List<String> paths(final TestUpstream server) {
        return server.requests().stream().map(TestUpstream::requested).toList();
    }

    @Test
    void cachesEachFileAsItCanChange() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var changing = Optional.of(FRESHNESS);

            final var release = repository.resource(RELEASE);
            assertEquals("dists/stable/InRelease", release.key().path());
            assertEquals(changing, release.freshness());
            assertEquals(Verification.UNVERIFIED, release.minimum());

            final var index = repository.resource(hashed(BINARY));
            assertEquals(BINARY + "by-hash/SHA256/" + DIGEST.hex(), index.key().path());
            assertEquals(Optional.empty(), index.freshness());
            assertEquals(Verification.VERIFIED, index.minimum());

            final var deb = repository.resource(DEB);
            assertEquals("a/1.0/-/pool/a_1.0_all.deb", deb.key().path());
            assertEquals(Optional.empty(), deb.freshness());
            assertEquals(Verification.VERIFIED, deb.minimum());

            final var unverified = repository.unverified(DEB);
            assertEquals("a/1.0/-/pool/a_1.0_all.deb/unverified", unverified.key().path());
            assertEquals(changing, unverified.freshness());
            assertEquals(Verification.UNVERIFIED, unverified.minimum());
        }
    }

    @Test
    void passesInReleaseOnAsTextWithoutItsLength() throws Exception {
        try (var server = serving(Map.of("/mirror" + RELEASE_PATH, file(IN_RELEASE, "Content-Type: text/html")));
                var repository = repository(10_000, server.mirrors("/mirror/"));
                var response = repository.source(RELEASE).fetch()) {
            assertEquals(IN_RELEASE, text(response));
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals(Optional.of("text/plain"), response.contentType());
            assertEquals(Set.of(), response.advertised());
            assertEquals(Optional.empty(), response.laterMirror());
        }
    }

    @Test
    void namesLaterMirrorThatSentInReleaseOrUncheckedPackage() throws Exception {
        final var deb = "/pool/a_1.0_all.deb";
        try (var server = serving(Map.of("/one" + RELEASE_PATH, status(503), "/two" + RELEASE_PATH, file(IN_RELEASE),
                "/one" + deb, status(503), "/two" + deb, file(CONTENT)));
                var repository = repository(10_000, server.mirrors("/one/", "/two/"))) {
            final var later = Optional.of("localhost:" + server.port());
            try (var response = repository.source(RELEASE).fetch()) {
                assertEquals(later, response.laterMirror());
            }
            try (var response = repository.source(DEB, Set.of()).fetch()) {
                assertEquals(later, response.laterMirror());
            }
            try (var response = repository.source(DEB, Set.of(DIGEST)).fetch()) {
                assertEquals(Optional.empty(), response.laterMirror());
            }
        }
    }

    @Test
    void refusesWebPageAsInRelease() throws Exception {
        try (var server = serving(Map.of(RELEASE_PATH, file("<html>"))); var repository = repository(server)) {
            final var failure = assertThrows(IOException.class, () -> repository.source(RELEASE).fetch());

            assertEquals("localhost:" + server.port() + ": not an InRelease that is served", failure.getMessage());
        }
    }

    @Test
    void refusesInReleaseAboveTheLargestFileOrSmallBody() throws Exception {
        final var large = IN_RELEASE + "\n".repeat(UpstreamClient.SMALL_BODY);
        try (var server = serving(Map.of(RELEASE_PATH, file(IN_RELEASE), "/large" + RELEASE_PATH, file(large)))) {
            try (var repository = repository(IN_RELEASE.length() - 1, server.mirrors())) {
                assertThrows(IOException.class, () -> repository.source(RELEASE).fetch());
            }
            try (var repository = repository(2L * UpstreamClient.SMALL_BODY, server.mirrors("/large/"))) {
                assertThrows(IOException.class, () -> repository.source(RELEASE).fetch());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { CONTENT, "", "a" })
    void givesIndexThatMayListPackagesWholeAndWithoutItsLength(final String content) throws Exception {
        final var index = hashed(BINARY);
        try (var server = serving(Map.of("/" + index.path(), file(content)));
                var repository = repository(server);
                var response = repository.source(index).fetch()) {
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals(Set.of(DIGEST), response.advertised());
            assertEquals(content, text(response));
        }
    }

    /** Whatever it holds, a translation in bzip2 too. */
    @Test
    void passesOtherIndexOnByItsHash() throws Exception {
        final var index = hashed("dists/stable/main/i18n/");
        try (var server = serving(Map.of("/" + index.path(), file("BZh9", "Content-Type: application/x-bzip2")));
                var repository = repository(server);
                var response = repository.source(index).fetch()) {
            assertEquals(OptionalLong.of(4), response.length());
            assertEquals(Optional.of("application/x-bzip2"), response.contentType());
            assertEquals("BZh9", text(response));
        }
    }

    @ParameterizedTest
    @CsvSource({ "main/binary-amd64/Packages, false", "main/binary-amd64/Packages.gz, false",
            "main/binary-amd64/Release, false", "main/Contents-amd64.gz, true" })
    void asksForNamedIndexByItsName(final String name, final boolean declared) throws Exception {
        final var listed = new SuiteRelease.Listed(DIGEST, CONTENT.length());
        try (var server = serving(Map.of("/dists/stable/" + name, file(CONTENT)));
                var repository = repository(server);
                var response = repository.source(named(name), listed).fetch()) {
            assertEquals(declared ? OptionalLong.of(CONTENT.length()) : OptionalLong.empty(), response.length());
            assertEquals(Set.of(DIGEST), response.advertised());
            assertEquals(CONTENT, text(response));
            assertEquals(List.of("/dists/stable/" + name), paths(server));
        }
    }

    @Test
    void takesNamedIndexWithoutDeclaredLength() throws Exception {
        final var chunked = response(200, "1\r\na\r\n0\r\n\r\n", "Transfer-Encoding: chunked");
        try (var server = serving(Map.of("/dists/stable/Release", chunked));
                var repository = repository(server);
                var response = repository.source(named("Release"), new SuiteRelease.Listed(DIGEST, 2)).fetch()) {
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals("a", text(response));
        }
    }

    /** The reason is all that shows here; that nothing is remembered of it shows in the application's tests. */
    @Test
    void findsNoIndexThatTheMirrorLacks() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            for (final var source : List.of(repository.source(hashed(BINARY)),
                    repository.source(named("Release"), new SuiteRelease.Listed(DIGEST, 1)))) {
                final var failure = assertThrows(FillException.class, source::fetch);

                assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
                assertEquals("localhost:" + server.port() + ": status 404", failure.getMessage());
            }
        }
    }

    @Test
    void refusesNamedIndexOfAnotherLength() throws Exception {
        try (var server = serving(Map.of("/dists/stable/Release", file(CONTENT)));
                var repository = repository(server)) {
            final ContentSource source =
                    repository.source(named("Release"), new SuiteRelease.Listed(DIGEST, CONTENT.length() + 1));
            final var failure = assertThrows(IOException.class, source::fetch);

            assertEquals(IOException.class, failure.getClass());
            assertEquals("localhost:" + server.port() + ": another length than InRelease names, the index has moved on",
                    failure.getMessage());
        }
    }

    @Test
    void passesPackageOnWithTheDigestsOnRecord() throws Exception {
        final var path = "/pool/a_1.0_all.deb";
        final var answer = file(CONTENT, "Content-Type: application/vnd.debian.binary-package");
        try (var server = serving(Map.of(path, answer));
                var repository = repository(server);
                var response = repository.source(DEB, Set.of(DIGEST)).fetch()) {
            assertEquals(OptionalLong.of(CONTENT.length()), response.length());
            assertEquals(Optional.of("application/vnd.debian.binary-package"), response.contentType());
            assertEquals(Set.of(DIGEST), response.advertised());
            assertEquals(CONTENT, text(response));
        }
    }

    @Test
    void refusesIndexAndPackageAboveTheLargestFile() throws Exception {
        final var index = hashed(BINARY);
        try (var server = serving(Map.of("/" + index.path(), file(CONTENT), "/pool/a_1.0_all.deb", file(CONTENT)))) {
            try (var repository = repository(CONTENT.length(), server.mirrors())) {
                for (final var source : List.of(repository.source(index), repository.source(DEB, Set.of(DIGEST)))) {
                    try (var response = source.fetch()) {
                        assertEquals(CONTENT, text(response));
                    }
                }
            }
            try (var repository = repository(CONTENT.length() - 1, server.mirrors())) {
                for (final var source : List.of(repository.source(index), repository.source(DEB, Set.of(DIGEST)))) {
                    assertThrows(IOException.class, () -> {
                        try (var response = source.fetch()) {
                            text(response);
                        }
                    });
                }
            }
        }
    }

    /** One of them may be denied, which shows only once the content is whole. */
    @Test
    void declaresNoLengthForPackageWithSeveralDigests() throws Exception {
        final var other = Digest.sha256Of(new byte[0]);
        try (var server = serving(Map.of("/pool/a_1.0_all.deb", file(CONTENT)));
                var repository = repository(server);
                var response = repository.source(DEB, Set.of(DIGEST, other)).fetch()) {
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals(Set.of(DIGEST, other), response.advertised());
        }
    }
}
