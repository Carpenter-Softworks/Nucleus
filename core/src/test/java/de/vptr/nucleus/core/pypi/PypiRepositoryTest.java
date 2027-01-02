package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.fill.TestFills.text;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static de.vptr.nucleus.core.upstream.UpstreamChecks.paths;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Limits;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.upstream.BrokenBodyException;
import de.vptr.nucleus.core.upstream.FetchDeniedException;
import de.vptr.nucleus.core.upstream.InterruptedRead;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamChecks;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PypiRepositoryTest {

    static final String FILENAME = "demo-1.0.tar.gz";
    static final PypiFile.Distribution DISTRIBUTION = new PypiFile.Distribution("demo", FILENAME);
    static final PypiFile.Metadata METADATA = new PypiFile.Metadata("demo", FILENAME);
    static final PypiFile.Page JSON = new PypiFile.Page("demo", true);
    static final PypiFile.Page HTML = new PypiFile.Page("demo", false);
    static final String CONTENT = "the content of a distribution";
    static final String CORE = "the content of its metadata";
    static final String PUBLIC_URL = "https://nucleus.example/pypi/";
    /** Paths at the mirror {@code /}: the page, the file and its metadata. */
    static final String PAGE = "/demo/";
    static final String FILE = "/files/" + FILENAME;
    static final String FILE_METADATA = FILE + ".metadata";
    static final String TYPE = "Content-Type: " + PypiFile.JSON_TYPE;
    static final Freshness FRESHNESS = new Freshness(Duration.ofMinutes(5), Duration.ofMinutes(1), false);
    private static final String NO_LINK = ": no link to the file that can be fetched";

    static String hex(final String algorithm, final String content) throws NoSuchAlgorithmException {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance(algorithm).digest(content.getBytes(StandardCharsets.US_ASCII)));
    }

    /** A repository whose mirrors are these paths of the server, {@code /} if none is named. */
    static PypiRepository repository(final TestUpstream server, final long largestFile, final String... roots)
            throws GeneralSecurityException, IOException {
        return repository(server, new ParsePlaces(2), largestFile, roots);
    }

    private static PypiRepository repository(final TestUpstream server, final ParsePlaces places,
            final long largestFile, final String... roots) throws GeneralSecurityException, IOException {
        return new PypiRepository(TestFills.repository(Format.PYPI, PUBLIC_URL, FRESHNESS, server.mirrors(roots)),
                largestFile, (host, cause) -> {
                }, Duration.ofMinutes(1), places, Limits.DEFAULTS.pypiPages());
    }

    static PypiRepository repository(final TestUpstream server) throws GeneralSecurityException, IOException {
        return repository(server, 10_000);
    }

    /** An entry of {@code files} for {@link #FILENAME} with this link, if any, and these members. */
    static String entry(final String link, final String... members) {
        final var all = Stream.concat(Stream.of("\"filename\":\"" + FILENAME + "\""), Stream
                .concat(link.isEmpty() ? Stream.of() : Stream.of("\"url\":\"" + link + "\""), Stream.of(members)));
        return "{" + String.join(",", all.toList()) + "}";
    }

    static String digests(final String member, final String algorithm, final String hex) {
        return "\"" + member + "\":{\"" + algorithm + "\":\"" + hex + "\"}";
    }

    /** A page of the project with these entries, as a mirror answers with it. */
    static String page(final String... entries) {
        return file("{\"files\":[" + String.join(",", entries) + "]}", TYPE);
    }

    /** The page whose entry links this and names the right digests of the file and of its metadata. */
    static String right(final String link) throws NoSuchAlgorithmException {
        return page(entry(link, digests("hashes", "sha256", hex("SHA-256", CONTENT)),
                digests("core-metadata", "sha256", hex("SHA-256", CORE))));
    }

    private static <T extends IOException> T assertFails(final Class<T> type, final String message,
            final TestUpstream server, final PypiRepository repository, final PypiFile file) {
        return TestFills.assertFails(type, "localhost:" + server.port() + message, repository.source(file));
    }

    /** What reads the page: that of either representation, or a file. */
    private static PypiFile wanted(final String kind) {
        return switch (kind) {
            case "json" -> JSON;
            case "html" -> HTML;
            default -> DISTRIBUTION;
        };
    }

    @Test
    void cachesUnderTheFilesPathWithWhatItNeeds() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            for (final var page : List.of(JSON, HTML)) {
                final var resource = repository.resource(page);

                assertEquals("pypi", resource.key().repository());
                assertTrue(resource.key().upstream().startsWith("localhost:" + server.port() + "#"));
                assertEquals(page.path(), resource.key().path());
                assertEquals(Optional.of(FRESHNESS), resource.freshness());
                assertEquals(Verification.UNVERIFIED, resource.minimum());
                assertFalse(resource.immutable());
            }
            for (final var file : List.of(DISTRIBUTION, METADATA)) {
                final var resource = repository.resource(file);

                assertEquals(file.path(), resource.key().path());
                assertEquals(Verification.CORRUPTION_CHECKED, resource.minimum());
                assertTrue(resource.immutable());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = { "application/vnd.pypi.simple.v1+json", "Application/VND.PyPI.Simple.v1+JSON ; charset=utf-8" })
    void asksForTheJsonPageForEitherRepresentation(final String type) throws Exception {
        final var document = "{\"files\":[{\"filename\":\"" + FILENAME + "\",\"url\":\"x\"}]}";
        try (var server = serving(Map.of(PAGE, file(document, "Content-Type: " + type)));
                var repository = repository(server)) {
            for (final var page : List.of(JSON, HTML)) {
                try (var response = repository.source(page).fetch()) {
                    assertEquals(Optional.of(page.contentType()), response.contentType());
                    assertEquals(OptionalLong.empty(), response.length());
                    assertEquals(Set.of(), response.advertised());
                    assertEquals(Optional.empty(), response.laterMirror());
                    final var body = text(response);
                    assertEquals(page.json(), body.startsWith("{"), body);
                    assertTrue(body.contains(PUBLIC_URL + "demo/" + FILENAME), body);
                }
            }
            assertEquals(List.of(PAGE, PAGE), paths(server));
            assertTrue(server.requests().stream()
                    .allMatch(head -> head.contains("Accept: " + PypiFile.JSON_TYPE + "\r\n")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "Content-Type: application/json", "Content-Type: text/html",
            "Content-Type: application/vnd.pypi.simple.v1+html" })
    void refusesPageOfAnotherType(final String header) throws Exception {
        final var headers = header.isEmpty() ? new String[0] : new String[] { header };
        try (var server = serving(Map.of(PAGE, file("{\"files\":[]}", headers))); var repository = repository(server)) {
            for (final var wanted : List.of(JSON, HTML, DISTRIBUTION, METADATA)) {
                final var failure =
                        assertFails(RefusedContentException.class, ": no JSON page", server, repository, wanted);

                assertEquals(RefusedContentException.class, failure.getClass());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({ "404, false", "410, false", "404, true", "410, true" })
    void findsNoPageAtEitherMirror(final int status, final boolean later) throws Exception {
        try (var server = serving(Map.of("/one" + PAGE, status(later ? 503 : status), "/two" + PAGE, status(status)));
                var repository = repository(server, 1000, "/one/", "/two/")) {
            for (final var wanted : List.of(JSON, DISTRIBUTION)) {
                final var failure = assertFails(FillException.class, ": status " + status, server, repository, wanted);

                assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            }
            final var asked = later ? List.of("/one" + PAGE, "/two" + PAGE) : List.of("/one" + PAGE);
            // Once for each of the two.
            assertEquals(Collections.nCopies(2, asked).stream().flatMap(List::stream).toList(), paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 403, 500 })
    void failsAtAnotherStatus(final int status) throws Exception {
        try (var server = serving(Map.of(PAGE, status(status))); var repository = repository(server)) {
            final var failure = assertFails(IOException.class, ": status " + status, server, repository, JSON);

            assertEquals(status == 500, failure instanceof UpstreamUnavailableException);
        }
    }

    @Test
    void namesTheLaterMirrorThatSentThePage() throws Exception {
        try (var server = serving(Map.of("/one" + PAGE, status(503), "/two" + PAGE, page()));
                var repository = repository(server, 1000, "/one/", "/two/");
                var response = repository.source(JSON).fetch()) {
            assertEquals(Optional.of("localhost:" + server.port()), response.laterMirror());
            assertEquals("{\"files\":[]}", text(response));
            assertEquals(List.of("/one" + PAGE, "/two" + PAGE), paths(server));
        }
    }

    @Test
    void takesTheFileAndItsMetadataFromWhereThePageSays() throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(PAGE, right(server.url("localhost", FILE).toString()));
            files.put(FILE, file(CONTENT, "Content-Type: application/x-tar"));
            files.put(FILE_METADATA, file(CORE, "Content-Type: text/plain"));

            try (var response = repository.source(DISTRIBUTION).fetch()) {
                assertEquals(Set.of(new Digest(DigestAlgorithm.SHA256, hex("SHA-256", CONTENT))),
                        response.advertised());
                assertEquals(OptionalLong.of(CONTENT.length()), response.length());
                assertEquals(Optional.of("application/x-tar"), response.contentType());
                assertEquals(Optional.empty(), response.laterMirror());
                assertEquals(CONTENT, text(response));
            }
            try (var response = repository.source(METADATA).fetch()) {
                assertEquals(Set.of(new Digest(DigestAlgorithm.SHA256, hex("SHA-256", CORE))), response.advertised());
                assertEquals(Optional.of("text/plain"), response.contentType());
                assertEquals(CORE, text(response));
            }
            // The page that was read for the file serves its metadata.
            assertEquals(List.of(PAGE, FILE, FILE_METADATA), paths(server));
            assertTrue(server.requests().getFirst().contains("Accept: " + PypiFile.JSON_TYPE + "\r\n"));
            assertTrue(server.requests().get(1).contains("Accept: */*\r\n"));
            assertTrue(server.requests().getLast().contains("Accept: */*\r\n"));
        }
    }

    /** At the first mirror or a later one, which {@code PypiFillTest} tells apart. */
    @Test
    void findsNoFileThatThePageDoesNotList() throws Exception {
        try (var server = serving(Map.of(PAGE, page("{\"filename\":\"demo-2.0.tar.gz\"}")));
                var repository = repository(server)) {
            for (final var wanted : List.of(DISTRIBUTION, METADATA)) {
                final var failure = assertFails(FillException.class, ": no such file", server, repository, wanted);

                assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            }
            // The page that was read for the first serves the second.
            assertEquals(List.of(PAGE), paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "\"core-metadata\":false", "\"core-metadata\":true",
            "\"core-metadata\":{\"blake2b_256\":\"00\"}", "\"core-metadata\":{\"sha256\":\"secret\"}" })
    void findsNoMetadataWithoutKnownDigest(final String member) throws Exception {
        final var entry = member.isEmpty() ? entry("x") : entry("x", member);
        try (var server = serving(Map.of(PAGE, page(entry))); var repository = repository(server)) {
            final var failure =
                    assertFails(FillException.class, ": no metadata with a known digest", server, repository, METADATA);

            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            assertEquals(List.of(PAGE), paths(server));
        }
    }

    /** The digests that the file is advertised with, for these members of its entry. */
    private static Set<Digest> advertised(final String... members) throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(PAGE, page(entry(FILE, members)));
            files.put(FILE, file(CONTENT));
            try (var response = repository.source(DISTRIBUTION).fetch()) {
                assertEquals(List.of(PAGE, FILE), paths(server));
                return response.advertised();
            }
        }
    }

    @Test
    void advertisesEveryDigestThatItKnows() throws Exception {
        final var md5 = hex("MD5", CONTENT);
        final var sha256 = hex("SHA-256", CONTENT);

        assertEquals(Set.of(new Digest(DigestAlgorithm.MD5, md5), new Digest(DigestAlgorithm.SHA256, sha256)),
                advertised("\"hashes\":{\"sha256\":\"" + sha256 + "\",\"md5\":\"" + md5 + "\",\"other\":\"x\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"size\":1", "\"hashes\":{}", "\"hashes\":{\"blake2b_256\":\"00\"}",
            "\"hashes\":{\"md5\":\"00000000000000000000000000000000\",\"sha256\":\"secret\"}" })
    void refusesFileWithoutKnownDigestBeforeTheDownload(final String member) throws Exception {
        try (var server = serving(Map.of(PAGE, page(entry(FILE, member)))); var repository = repository(server)) {
            assertFails(UntrustedContentException.class, ": no digest of the file that can be checked", server,
                    repository, DISTRIBUTION);

            assertEquals(List.of(PAGE), paths(server));
        }
    }

    /** The page is at {@code /demo/}. A {@code %2B} stays as it is, and a fragment is not sent. */
    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = { "../files/a%2Bb.tar.gz | /files/a%2Bb.tar.gz | /files/a%2Bb.tar.gz.metadata",
                    "a.tar.gz#sha256=00 | /demo/a.tar.gz | /demo/a.tar.gz.metadata",
                    "/f/a.tar.gz?key=a%2Fb&x=1?2#sha256=00 | /f/a.tar.gz?key=a%2Fb&x=1?2 "
                            + "| /f/a.tar.gz.metadata?key=a%2Fb&x=1?2",
                    "/f/a.tar.gz? | /f/a.tar.gz? | /f/a.tar.gz.metadata?" })
    void resolvesTheLinkAgainstThePage(final String link, final String path, final String metadata) throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(PAGE, right(link));
            files.put(path, file(CONTENT));
            files.put(metadata, file(CORE));

            try (var response = repository.source(DISTRIBUTION).fetch()) {
                assertEquals(CONTENT, text(response));
            }
            try (var response = repository.source(METADATA).fetch()) {
                assertEquals(CORE, text(response));
            }
            assertEquals(List.of(PAGE, path, metadata), paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void findsFileInThePageThatWasServed(final boolean json) throws Exception {
        try (var server = serving(Map.of(PAGE, right(FILE), FILE, file(CONTENT)));
                var repository = repository(server)) {
            try (var response = repository.source(json ? JSON : HTML).fetch()) {
                response.body().readAllBytes();
            }

            TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));

            assertEquals(List.of(PAGE, FILE), paths(server));
        }
    }

    @Test
    void fetchesThePageThatItServesAndTakesFilesFromIt() throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(PAGE, right(FILE));
            files.put(FILE, file(CONTENT));
            files.put("/newer", file(CONTENT));
            TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));
            files.put(PAGE, right("/newer"));

            try (var response = repository.source(JSON).fetch()) {
                response.body().readAllBytes();
            }
            TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));

            assertEquals(List.of(PAGE, FILE, PAGE, "/newer"), paths(server));
        }
    }

    /** Its declared length says so before it is read. */
    @Test
    void asksForPageTooLargeToKeepWithEveryFile() throws Exception {
        final var page = right(FILE);
        final var document = page.substring(page.indexOf('{'));
        final var large = file(document + " ".repeat(RecentPages.MAX_PAGE + 1 - document.length()), TYPE);
        try (var server = serving(Map.of(PAGE, large, FILE, file(CONTENT)));
                var repository = repository(server, RecentPages.MAX_PAGE + 1L)) {
            TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));
            TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));

            // The first of them also learns that it is too large.
            assertEquals(List.of(PAGE, PAGE, FILE, PAGE, FILE), paths(server));
        }
    }

    @Test
    void neverLooksFileUpInThePageOfAnotherMirror() throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server, 1000, "/one/", "/two/")) {
            files.put("/one" + PAGE, status(503));
            files.put("/two" + PAGE, right("/two" + FILE));
            files.put("/two" + FILE, file(CONTENT));
            TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));

            files.put("/one" + PAGE, right("/one" + FILE));
            files.put("/one" + FILE_METADATA, file(CORE));
            TestFills.assertFetches(CORE, repository.source(METADATA));

            assertEquals(List.of("/one" + PAGE, "/two" + PAGE, "/two" + FILE, "/one" + PAGE, "/one" + FILE_METADATA),
                    paths(server));
        }
    }

    /** The first mirror's kept page does not list the file, and the later one's, which was just served, does. */
    @Test
    void looksFileUpInThePageJustSentByLaterMirror() throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        final var newer = "demo-2.0.tar.gz";
        try (var server = serving(files); var repository = repository(server, 1000, "/one/", "/two/")) {
            files.put("/one" + PAGE, right("/one" + FILE));
            files.put("/one" + FILE, file(CONTENT));
            TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));

            files.put("/one" + PAGE, status(503));
            files.put("/two" + PAGE, page("{\"filename\":\"" + newer + "\",\"url\":\"/two/files/" + newer + "\","
                    + digests("hashes", "sha256", hex("SHA-256", CORE)) + "}"));
            files.put("/two/files/" + newer, file(CORE));
            try (var response = repository.source(JSON).fetch()) {
                response.body().readAllBytes();
            }
            TestFills.assertFetches(CORE, repository.source(new PypiFile.Distribution("demo", newer)));

            assertEquals(List.of("/one" + PAGE, "/one" + FILE, "/one" + PAGE, "/two" + PAGE, "/one" + PAGE,
                    "/two/files/" + newer), paths(server));
        }
    }

    /** The test holds every place, and the look-up waits for one with the page already read. */
    @Test
    void runsNoMoreLookUpsAtOnceThanThereArePlaces() throws Exception {
        final var release = new CountDownLatch(1);
        final var count = 2;
        final var places = new ParsePlaces(count);
        final var held = new CountDownLatch(count);
        try (var server = serving(Map.of(PAGE, right(FILE), FILE, file(CONTENT)));
                var repository = repository(server, places, 10_000)) {
            final var holders = Stream.generate(() -> Thread.ofVirtual().start(new FutureTask<>(() -> places.run(() -> {
                held.countDown();
                UpstreamChecks.await(() -> release.getCount() == 0);
                return "held";
            })))).limit(count).toList();
            final var looked = new FutureTask<>(() -> {
                TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));
                return "found";
            });
            try {
                assertTrue(held.await(10, TimeUnit.SECONDS));
                final var looker = Thread.ofVirtual().start(looked);

                UpstreamChecks
                        .await(() -> looker.getState() == Thread.State.WAITING && Stream.of(looker.getStackTrace())
                                .anyMatch(frame -> ParsePlaces.class.getName().equals(frame.getClassName())));
                assertEquals(List.of(PAGE), paths(server));
            } finally {
                release.countDown();
            }
            assertEquals("found", looked.get(10, TimeUnit.SECONDS));
            for (final var holder : holders) {
                holder.join();
            }
            assertEquals(List.of(PAGE, FILE), paths(server));
        }
    }

    @Test
    void resolvesRelativeLinkAgainstWhereThePageWasRedirectedTo() throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server)) {
            files.put(PAGE, TestUpstream.redirect(302, "/moved/demo/"));
            files.put("/moved/demo/", right(FILENAME));
            files.put("/moved/demo/" + FILENAME, file(CONTENT));

            try (var response = repository.source(DISTRIBUTION).fetch()) {
                assertEquals(CONTENT, text(response));
            }
            assertEquals(List.of(PAGE, "/moved/demo/", "/moved/demo/" + FILENAME), paths(server));

            // The page that is kept has the same URL.
            files.put("/moved/demo/" + FILENAME + ".metadata", file(CORE));
            TestFills.assertFetches(CORE, repository.source(METADATA));

            assertEquals("/moved/demo/" + FILENAME + ".metadata", paths(server).getLast());
            assertEquals(4, paths(server).size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "\"url\":1", "\"url\":null", "\"url\":\"https://secret %\"",
            "\"url\":\"https://[::1]\"", "\"url\":\"https://localhost\"", "\"url\":\"//localhost?secret\"" })
    void failsWithoutLinkThatCanBeFetched(final String member) throws Exception {
        final var hashes = digests("hashes", "sha256", hex("SHA-256", CONTENT));
        final var entry = member.isEmpty() ? entry("", hashes) : entry("", hashes, member);
        try (var server = serving(Map.of(PAGE, page(entry))); var repository = repository(server)) {
            final var failure = assertFails(IOException.class, NO_LINK, server, repository, DISTRIBUTION);

            assertEquals(IOException.class, failure.getClass());
            assertEquals(List.of(PAGE), paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "https://elsewhere.example/demo-1.0.tar.gz", "http://localhost/demo-1.0.tar.gz",
            "ftp://localhost/secret", "mailto:secret", "https:secret", "file:///secret" })
    void leavesTheClientToRefuseWhereTheLinkLeads(final String link) throws Exception {
        try (var server = serving(Map.of(PAGE, right(link))); var repository = repository(server)) {
            for (final var wanted : List.of(DISTRIBUTION, METADATA)) {
                final var refusal = assertThrows(FetchDeniedException.class, () -> repository.source(wanted).fetch());
                assertFalse(refusal.toString().contains("secret"), refusal::toString);
            }

            assertEquals(List.of(PAGE), paths(server));
        }
    }

    @ParameterizedTest
    @CsvSource({ "404, : status 404", "500, : status 500" })
    void failsIfTheFileCannotBeFetched(final int status, final String message) throws Exception {
        try (var server = serving(Map.of(PAGE, right(FILE), FILE, status(status)));
                var repository = repository(server)) {
            final var failure = assertFails(IOException.class, message, server, repository, DISTRIBUTION);

            assertEquals(status == 404, failure instanceof FillException);
            assertEquals(status == 500, failure instanceof UpstreamUnavailableException);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { PAGE, FILE })
    void takesEverythingFromTheNextMirrorIfTheFirstIsUnavailable(final String unavailable) throws Exception {
        final var files = new ConcurrentHashMap<String, String>();
        try (var server = serving(files); var repository = repository(server, 1000, "/one/", "/two/")) {
            files.put("/one" + PAGE, PAGE.equals(unavailable) ? status(503) : right("/one" + FILE));
            files.put("/one" + FILE, status(503));
            // Another digest than on the first mirror's page, which must not come with the second's file.
            final var md5 = hex("MD5", CONTENT);
            files.put("/two" + PAGE, page(entry("/two" + FILE, digests("hashes", "md5", md5))));
            files.put("/two" + FILE, file(CONTENT));

            try (var response = repository.source(DISTRIBUTION).fetch()) {
                assertEquals(Set.of(new Digest(DigestAlgorithm.MD5, md5)), response.advertised());
                assertEquals(CONTENT, text(response));
            }
            assertEquals(PAGE.equals(unavailable) ? List.of("/one" + PAGE, "/two" + PAGE, "/two" + FILE)
                    : List.of("/one" + PAGE, "/one" + FILE, "/two" + PAGE, "/two" + FILE), paths(server));
        }
    }

    /** With {@code artifactBaseUrl}. */
    @Nested
    class ProxyIndex {

        /** A repository whose configuration names this path of the server as the place of the index's files. */
        private static PypiRepository proxyIndex(final TestUpstream server, final String files, final String... roots)
                throws GeneralSecurityException, IOException {
            return new PypiRepository(new Repository("pypi", Format.PYPI, URI.create(PUBLIC_URL),
                    Set.of(Repository.ANONYMOUS), server.mirrors(roots), Optional.empty(), FRESHNESS, Set.of(),
                    Optional.of(server.url("localhost", files))), 10_000, (host, cause) -> {
                    }, Duration.ofMinutes(1), new ParsePlaces(2), Limits.DEFAULTS.pypiPages());
        }

        /** The page is redirected, and its relative link is below the place only as seen from where it went. */
        @Test
        void fetchesFileOfSecondSpellingFromTheUpstreamsLink() throws Exception {
            final var files = new ConcurrentHashMap<String, String>();
            final var path = "-/files/ab/" + FILENAME;
            try (var server = serving(files); var repository = proxyIndex(server, "/moved/")) {
                files.put(PAGE, TestUpstream.redirect(302, "/moved/demo/"));
                files.put("/moved/demo/", right("../ab/" + FILENAME));
                files.put("/moved/ab/" + FILENAME, file(CONTENT));

                try (var response = repository.source(JSON).fetch()) {
                    final var body = text(response);
                    assertTrue(body.contains("\"" + PUBLIC_URL + path + "\""), body);
                }
                final var asked = PypiFile.of(path, "").orElseThrow();
                TestFills.assertFetches(CONTENT, repository.source(asked));

                assertEquals("/moved/ab/" + FILENAME, paths(server).getLast());

                // The key does not change the links of the HTML page.
                try (var response = repository.source(HTML).fetch()) {
                    final var body = text(response);
                    assertTrue(body.contains("demo/" + FILENAME), body);
                    assertFalse(body.contains("-/files/"), body);
                }
            }
        }

        @Test
        void servesPageWithLinkAboveTheLimitButFetchesNothingByIt() throws Exception {
            final var files = new ConcurrentHashMap<String, String>();
            final var other = "demo-2.0.tar.gz";
            try (var server = serving(files); var repository = proxyIndex(server, "/files/")) {
                final var hashes = digests("hashes", "sha256", hex("SHA-256", CONTENT));
                files.put(PAGE, page(entry("/files/" + "secret/".repeat(1200) + FILENAME, hashes),
                        "{\"filename\":\"" + other + "\",\"url\":\"/files/" + other + "\"}"));

                try (var response = repository.source(JSON).fetch()) {
                    final var body = text(response);
                    assertTrue(body.contains("\"" + PUBLIC_URL + "demo/" + FILENAME + "\""), body);
                    assertTrue(body.contains("\"" + PUBLIC_URL + "-/files/" + other + "\""), body);
                    assertFalse(body.contains("secret"), body);
                }
                final var failure = assertFails(IOException.class, NO_LINK, server, repository, DISTRIBUTION);

                assertFalse(failure.toString().contains("secret"), failure::toString);
                assertEquals(List.of(PAGE), paths(server));
            }
        }

        @Test
        void linksInTheFirstSpellingForLaterMirrorWhoseFilesLieElsewhere() throws Exception {
            try (var server = serving(Map.of("/one" + PAGE, status(503), "/two" + PAGE, right("/two" + FILE)));
                    var repository = proxyIndex(server, "/files/", "/one/", "/two/");
                    var response = repository.source(JSON).fetch()) {
                final var body = text(response);

                assertTrue(body.contains("\"" + PUBLIC_URL + "demo/" + FILENAME + "\""), body);
                assertFalse(body.contains("-/files/"), body);
            }
        }
    }

    /** Where the upstream's login goes with the link that a page names. */
    @Nested
    class Login {

        private final Map<String, String> files = new ConcurrentHashMap<>();
        private final Map<String, String> elsewhere = new ConcurrentHashMap<>();

        /** The upstream is at {@code /simple/}, the file that its page names at {@link #FILE}. */
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void goesWithLinkOutsideTheUrlsPathOnlyIfItsPathIsListed(final boolean listed) throws Exception {
            try (var origin = serving(this.files);
                    var repository = loggingIn(origin, "/simple/", listed ? Set.of("/files/") : Set.of(), Set.of())) {
                this.files.put("/simple" + PAGE, right(FILE));
                this.files.put(FILE, file(CONTENT));

                TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));

                UpstreamChecks.assertLogin(origin, FILE, listed);
            }
        }

        /**
         * The other host is allowed. The link is at the origin, which the page names unless it was redirected there, or
         * at the other host.
         */
        @ParameterizedTest
        @CsvSource({ "false, false", "true, false", "false, true" })
        void goesWithTheLinkOnlyFromAndToTheOrigin(final boolean redirected, final boolean elsewhereLinked)
                throws Exception {
            try (var origin = serving(this.files);
                    var other = serving(this.elsewhere);
                    var repository = loggingIn(origin, "/", Set.of(), Set.of("localhost:" + other.port()))) {
                final var target = elsewhereLinked ? other : origin;
                final var page = right(target.url("localhost", FILE).toString());
                this.files.put(PAGE,
                        redirected ? TestUpstream.redirect(302, other.url("localhost", PAGE).toString()) : page);
                this.elsewhere.put(PAGE, page);
                this.files.put(FILE, file(CONTENT));
                this.elsewhere.put(FILE, file(CONTENT));

                TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));

                UpstreamChecks.assertLogin(origin, elsewhereLinked ? PAGE : FILE, !redirected);
                assertEquals(redirected || elsewhereLinked ? 1 : 0, other.requests().size());
                UpstreamChecks.assertNoLogin(other);

                // The page that is kept says the same of where it came from.
                TestFills.assertFetches(CONTENT, repository.source(DISTRIBUTION));

                UpstreamChecks.assertLogin(origin, elsewhereLinked ? PAGE : FILE, !redirected);
                assertEquals(redirected ? 1 : elsewhereLinked ? 2 : 0, other.requests().size());
                UpstreamChecks.assertNoLogin(other);
            }
        }

        private static PypiRepository loggingIn(final TestUpstream origin, final String path,
                final Set<String> credentialPaths, final Set<String> allowedHosts)
                throws GeneralSecurityException, IOException {
            return new PypiRepository(
                    TestFills.repository(Format.PYPI, PUBLIC_URL, FRESHNESS,
                            List.of(UpstreamChecks.withLogin(origin, path, credentialPaths, allowedHosts))),
                    10_000, (host, cause) -> {
                    }, Duration.ofMinutes(1), new ParsePlaces(2), Limits.DEFAULTS.pypiPages());
        }
    }

    /** The limit on a page, as the upstream sends it and as nucleus gives it out, and on a file. */
    @Nested
    class LargestFile {

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void failsAtPageThatGrowsBeyondItAsWritten(final boolean json) throws Exception {
            final var document = "{\"files\":[{\"filename\":\"" + FILENAME + "\"}]}";
            try (var server = serving(Map.of(PAGE, file(document, TYPE)));
                    var repository = repository(server, document.length() + 10);
                    var response = repository.source(json ? JSON : HTML).fetch()) {
                final var failure = assertThrows(RefusedContentException.class, () -> response.body().readAllBytes());

                assertEquals("The " + (json ? "rewritten" : "HTML") + " document is larger than allowed",
                        failure.getMessage());
            }
        }

        /** A length that is declared is refused before the body is read, a chunked body while it is. */
        @ParameterizedTest
        @CsvSource({ "json, false", "json, true", "html, false", "html, true", "file, false", "file, true" })
        void refusesPageLargerThanAllowed(final String kind, final boolean chunked) throws Exception {
            // Right in all but its size, so that only the limit refuses it.
            final var hashes = digests("hashes", "sha256", hex("SHA-256", CONTENT));
            final var large = "{\"files\":[" + entry(FILE, hashes) + "],\"name\":\"" + "x".repeat(1000) + "\"}";
            final var answer = chunked
                    ? TestUpstream.response(200, Integer.toHexString(large.length()) + "\r\n" + large + "\r\n0\r\n\r\n",
                            "Transfer-Encoding: chunked", TYPE)
                    : file(large, TYPE);
            try (var server = serving(Map.of(PAGE, answer, FILE, file(CONTENT)));
                    var repository = repository(server, 1000)) {
                final var wanted = wanted(kind);

                final var failure = assertThrows(IOException.class, () -> {
                    try (var response = repository.source(wanted).fetch()) {
                        response.body().readAllBytes();
                    }
                });

                assertEquals("localhost:" + server.port() + ": a body larger than allowed", failure.getMessage());
                assertEquals(List.of(PAGE), paths(server));
            }
        }

        @Test
        void refusesFileLargerThanAllowed() throws Exception {
            try (var server = serving(Map.of(PAGE, right(FILE), FILE, file("x".repeat(1001))));
                    var repository = repository(server, 1000)) {
                assertFails(IOException.class, ": a body larger than allowed", server, repository, DISTRIBUTION);
            }
        }
    }

    /** A page breaks off while its body is read, for a file inside the fetch. */
    @ParameterizedTest
    @ValueSource(strings = { "json", "html", "file" })
    void passesBrokenPageOnWithoutAskingFurther(final String kind) throws Exception {
        try (var server = TestUpstream.byHead((head, out) -> {
            TestUpstream.send(out, TestUpstream.response(200, "{", "Content-Length: 40", TYPE));
            out.close();
        }); var repository = repository(server, 10_000, "/one/", "/two/")) {
            assertThrows(BrokenBodyException.class, () -> {
                try (var response = repository.source(wanted(kind)).fetch()) {
                    response.body().readAllBytes();
                }
            });

            assertEquals(List.of("/one" + PAGE), paths(server));
        }
    }

    /**
     * A page is read for a file inside the fetch, and for a page through a parser while its body is read. An interrupt
     * has to end either as itself, since a broken body would let a stale copy stand in.
     */
    @ParameterizedTest
    @ValueSource(strings = { "json", "html", "file" })
    void interruptWhileReadingPageEndsTheRequest(final String kind) throws Exception {
        final var sent = new CountDownLatch(1);
        try (var server = TestUpstream.byHead((head, out) -> {
            // The start of a page and no more. The server goes on to read from the connection, and so sees the client
            // close it.
            TestUpstream.send(out, TestUpstream.response(200, "{\"name\":\"demo\",", "Content-Length: 40", TYPE));
            sent.countDown();
        }); var repository = repository(server)) {
            final var fetched = new CountDownLatch(1);
            final var wanted = wanted(kind);
            final var read = new InterruptedRead(() -> {
                try (var response = repository.source(wanted).fetch()) {
                    fetched.countDown();
                    response.body().readAllBytes();
                }
            });
            final var file = "file".equals(kind);

            assertTrue((file ? sent : fetched).await(10, TimeUnit.SECONDS));
            if (file) {
                // The page, which the adapter reads whole inside the fetch.
                read.awaitFrame(frame -> (RecentPages.class.getName() + "$CopiedBody").equals(frame.getClassName()));
            }
            read.interrupt();

            // The fetch of a file never got past the page.
            assertEquals(file ? 1 : 0, fetched.getCount());
            assertTimeoutPreemptively(Duration.ofSeconds(5), server::awaitClosed);
            assertEquals(List.of(PAGE), paths(server));
        }
    }

    /**
     * The body of the answer never ends, so that the server only gets past it once the connection is gone. It is
     * refused: compressed, of another type, or no JSON. For a file, a page is parsed while it arrives only if it is too
     * large to keep, and then it is asked for twice.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = { "page | /demo/ | gzip | application/vnd.pypi.simple.v1+json | 1000 | 1 | Content-Encoding",
                    "page | /demo/ | identity | text/html | 1000 | 1 | no JSON page",
                    "file | /demo/ | gzip | application/vnd.pypi.simple.v1+json | 1000 | 1 | Content-Encoding",
                    "file | /demo/ | identity | text/html | 1000 | 1 | no JSON page",
                    "file | /demo/ | identity | application/vnd.pypi.simple.v1+json | 16777217 | 2 | "
                            + "RefusedDocumentException: JSON that is not well-formed",
                    "file | /files/demo-1.0.tar.gz | gzip | application/x-tar | 1000 | 1 | Content-Encoding" })
    void closesTheAnswerThatItRefuses(final String kind, final String trickled, final String encoding,
            final String type, final int length, final int answers, final String reason) throws Exception {
        final var gone = new CountDownLatch(answers);
        final var files = new ConcurrentHashMap<String, String>();
        final var head = TestUpstream.response(200, "", "Content-Length: " + length, "Content-Encoding: " + encoding,
                "Content-Type: " + type);
        try (var server = UpstreamChecks.trickling(trickled, head, files, gone);
                var repository = repository(server, RecentPages.MAX_PAGE + 1L)) {
            files.put(PAGE, right(FILE));

            final var refusal = assertThrows(IOException.class,
                    () -> repository.source("page".equals(kind) ? JSON : DISTRIBUTION).fetch());

            // Nothing may follow the reason of a refused document, such as a quote of it.
            assertTrue(reason.startsWith("RefusedDocumentException") ? refusal.toString().endsWith(reason)
                    : refusal.toString().contains(reason), refusal::toString);

            assertTrue(gone.await(10, TimeUnit.SECONDS), "the connection is still open");
        }
    }

    @Test
    void asksNothingOnceClosed() throws Exception {
        try (var server = serving(Map.of())) {
            final var repository = repository(server);
            repository.close();

            assertThrows(IOException.class, () -> repository.source(DISTRIBUTION).fetch());

            assertEquals(List.of(), server.requests());
        }
    }
}
