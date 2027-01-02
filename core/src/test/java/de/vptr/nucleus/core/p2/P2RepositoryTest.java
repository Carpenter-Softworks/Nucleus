package de.vptr.nucleus.core.p2;

import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.requested;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.fill.UpstreamResponse;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.parse.UnpackedEntry;
import de.vptr.nucleus.core.parse.Zips;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.BrokenBodyException;
import de.vptr.nucleus.core.upstream.InterruptedRead;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class P2RepositoryTest {

    static final P2File.Index INDEX = new P2File.Index("nested/");
    static final P2File.Metadata COMPOSITE = new P2File.Metadata("", P2File.Metadata.Name.COMPOSITE_CONTENT);
    static final P2File.Artifact ARTIFACT = new P2File.Artifact(P2File.Artifact.Kind.PLUGIN, "a.b", "1.2.3", "nested/");
    static final String CONTENT = "the content of an artifact";
    static final String PUBLIC_URL = "https://nucleus.example/p2/";
    static final Freshness FRESHNESS = new Freshness(Duration.ofMinutes(5), Duration.ofMinutes(1), false);
    static final String JAR_PATH = "/compositeContent.jar";
    static final String XML_PATH = "/compositeContent.xml";
    static final String ARTIFACT_PATH = "/nested/plugins/a.b_1.2.3.jar";
    static final String DOCUMENT = "<repository><children size='1'><child location='a'/></children></repository>";
    private static final String REWRITTEN = "<?xml version='1.0' encoding='UTF-8'?>\n<repository><children size=\"1\">"
            + "<child location=\"" + PUBLIC_URL + "a/\"/></children></repository>";

    /** A repository whose mirrors are these paths of the server, {@code /} if none is named. */
    static P2Repository repository(final TestUpstream server, final long largestFile,
            final P2Repository.LeftOutListener leftOut, final String... roots)
            throws GeneralSecurityException, IOException {
        final var configured = new Repository("p2", Format.P2, URI.create(PUBLIC_URL), Set.of(Repository.ANONYMOUS),
                server.mirrors(roots), Optional.empty(), FRESHNESS, Set.of(), Optional.empty());
        return new P2Repository(configured, List.of(configured), largestFile, (host, cause) -> {
        }, leftOut, Duration.ofMinutes(1), new ParsePlaces(2));
    }

    static P2Repository repository(final TestUpstream server, final String... roots)
            throws GeneralSecurityException, IOException {
        return repository(server, 1_000_000, (document, what) -> {
        }, roots);
    }

    /** A JAR with this one entry, one {@code char} per byte, as the server sends it. */
    static String jar(final String entry, final String document) throws IOException {
        return new String(Zips.zip(List.of(Map.entry(entry, document))), ISO_8859_1);
    }

    static String jar(final String document) throws IOException {
        return jar(COMPOSITE.entry(), document);
    }

    /** A JAR whose one entry does not have the checksum that follows it. */
    static byte[] damaged(final String entry, final String document) throws IOException {
        return Zips.wrongChecksum(Zips.zip(List.of(Map.entry(entry, document))), 0);
    }

    /** What an artifacts document says of {@link #ARTIFACT}, with these names and values of checksums. */
    static String listing(final String... checksums) {
        final var properties = new StringBuilder();
        for (var i = 0; i < checksums.length; i += 2) {
            properties.append("<property name='download.checksum.").append(checksums[i]).append("' value='")
                    .append(checksums[i + 1]).append("'/>");
        }
        return "<repository><artifacts><artifact classifier='osgi.bundle' id='a.b' version='1.2.3'><properties>"
                + properties + "</properties></artifact></artifacts></repository>";
    }

    static ListedArtifact listed(final P2Repository repository, final String... checksums) throws IOException {
        final var bytes = jar("artifacts.xml", listing(checksums)).getBytes(ISO_8859_1);
        return repository.listed(ARTIFACT, new ByteArrayInputStream(bytes)).orElseThrow();
    }

    static String hex(final DigestAlgorithm algorithm) {
        return Digest.ofBytes(algorithm, algorithm.newMessageDigest().digest(CONTENT.getBytes(UTF_8))).hex();
    }

    private static List<String> paths(final TestUpstream server) {
        return server.requests().stream().map(TestUpstream::requested).toList();
    }

    private static String text(final UpstreamResponse response) throws IOException {
        return new String(response.body().readAllBytes(), ISO_8859_1);
    }

    /** The document inside the JAR that the response sends. */
    private static String unpacked(final UpstreamResponse response, final P2File.Metadata metadata) throws IOException {
        try (var entry = new UnpackedEntry(response.body(), metadata.entry())) {
            return new String(entry.readAllBytes(), UTF_8);
        }
    }

    /** Fetches the document and reads all of it, expecting a failure. */
    private static <T extends IOException> T failsToRead(final Class<T> type, final P2Repository repository) {
        return assertThrows(type, () -> {
            try (var response = repository.source(COMPOSITE).fetch()) {
                response.body().readAllBytes();
            }
        });
    }

    @Test
    void cachesUnderThePathWithWhatItNeeds() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var index = repository.resource(INDEX);
            final var document = repository.resource(COMPOSITE);
            final var artifact = repository.resource(ARTIFACT);

            assertEquals("p2", index.key().repository());
            assertTrue(index.key().upstream().startsWith("localhost:" + server.port() + "#"));
            assertEquals("nested/p2.index", index.key().path());
            assertEquals("compositeContent.jar", document.key().path());
            assertEquals("plugins/a.b/1.2.3/-/nested", artifact.key().path());
            for (final var changing : List.of(index, document)) {
                assertEquals(Optional.of(FRESHNESS), changing.freshness());
                assertEquals(Verification.UNVERIFIED, changing.minimum());
                assertFalse(changing.immutable());
            }
            assertTrue(artifact.immutable());
            assertEquals(Verification.CORRUPTION_CHECKED, artifact.minimum());
        }
    }

    @Test
    void passesTheIndexOnAsItIs() throws Exception {
        try (var server = serving(Map.of("/nested/p2.index", file("version=1", "Content-Type: text/x-index")));
                var repository = repository(server);
                var response = repository.source(INDEX).fetch()) {
            assertEquals(OptionalLong.of(9), response.length());
            assertEquals(Optional.of("text/x-index"), response.contentType());
            assertEquals(Set.of(), response.advertised());
            assertEquals(Optional.empty(), response.laterMirror());
            assertEquals("version=1", text(response));
        }
    }

    @Test
    void takesAnIndexOfTheLargestSize() throws Exception {
        final var index = "x".repeat(64 * 1024);
        try (var server = serving(Map.of("/nested/p2.index", file(index)));
                var repository = repository(server);
                var response = repository.source(INDEX).fetch()) {
            assertEquals(index, text(response));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void refusesAnIndexThatIsLarger(final boolean chunked) throws Exception {
        final var index = "x".repeat(64 * 1024 + 1);
        final var answer = chunked ? TestUpstream.response(200,
                Integer.toHexString(index.length()) + "\r\n" + index + "\r\n0\r\n\r\n", "Transfer-Encoding: chunked")
                : file(index);
        try (var server = serving(Map.of("/nested/p2.index", answer)); var repository = repository(server)) {
            final var failure = assertThrows(IOException.class, () -> {
                try (var response = repository.source(INDEX).fetch()) {
                    response.body().readAllBytes();
                }
            });

            assertEquals("localhost:" + server.port() + ": a body larger than allowed", failure.getMessage());
        }
    }

    @ParameterizedTest
    @EnumSource(P2File.Metadata.Name.class)
    void rewritesEachDocumentFromTheJar(final P2File.Metadata.Name name) throws Exception {
        final var document = new P2File.Metadata("", name);
        final var files = Map.of("/" + document.path(),
                file(jar(document.entry(), DOCUMENT), "Content-Type: application/x-other"));
        try (var server = serving(files);
                var repository = repository(server);
                var response = repository.source(document).fetch()) {
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals(Optional.of("application/java-archive"), response.contentType());
            assertEquals(Set.of(), response.advertised());
            assertEquals(Optional.empty(), response.laterMirror());
            assertEquals(REWRITTEN, unpacked(response, document));
            assertEquals(List.of("/" + document.path()), paths(server));
        }
    }

    @ParameterizedTest
    @EnumSource(P2File.Metadata.Name.class)
    void packsEachDocumentThatIsThereAsXmlOnly(final P2File.Metadata.Name name) throws Exception {
        final var document = new P2File.Metadata("", name);
        try (var server = serving(Map.of("/" + document.xmlPath(), file(DOCUMENT)));
                var repository = repository(server);
                var response = repository.source(document).fetch()) {
            assertEquals(Optional.of("application/java-archive"), response.contentType());
            assertEquals(REWRITTEN, unpacked(response, document));
            assertEquals(List.of("/" + document.path(), "/" + document.xmlPath()), paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 401, 403, 404, 410 })
    void asksForTheXmlAtAnotherStatusOfTheJar(final int status) throws Exception {
        try (var server = serving(Map.of(JAR_PATH, status(status), XML_PATH, file(DOCUMENT)));
                var repository = repository(server);
                var response = repository.source(COMPOSITE).fetch()) {
            assertEquals(REWRITTEN, unpacked(response, COMPOSITE));
            assertEquals(List.of(JAR_PATH, XML_PATH), paths(server));
        }
    }

    @ParameterizedTest
    @CsvSource({ "401, 404, 401", "403, 410, 403", "404, 404, 404", "410, 410, 410", "404, 403, 403", "401, 403, 403" })
    void lacksDocumentOnlyIfBothFormsAreMissing(final int jar, final int xml, final int reported) throws Exception {
        try (var server = serving(Map.of(JAR_PATH, status(jar), XML_PATH, status(xml)));
                var repository = repository(server)) {
            final var failure = assertThrows(IOException.class, () -> repository.source(COMPOSITE).fetch());

            assertEquals("localhost:" + server.port() + ": status " + reported, failure.getMessage());
            assertEquals(reported >= 404, failure instanceof FillException);
            assertEquals(List.of(JAR_PATH, XML_PATH), paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 429, 503 })
    void goesToTheNextMirrorWithoutAskingForTheXml(final int status) throws Exception {
        try (var server = serving(Map.of("/one" + JAR_PATH, status(status), "/two" + JAR_PATH, file(jar(DOCUMENT))));
                var repository = repository(server, "/one/", "/two/");
                var response = repository.source(COMPOSITE).fetch()) {
            assertEquals(REWRITTEN, unpacked(response, COMPOSITE));
            assertEquals(Optional.of("localhost:" + server.port()), response.laterMirror());
            assertEquals(List.of("/one" + JAR_PATH, "/two" + JAR_PATH), paths(server));
        }
    }

    /** Against the second mirror's own URL, the location would lie outside every upstream. */
    @Test
    void resolvesLaterMirrorsLocationsAgainstTheFirst() throws Exception {
        final var document = "<repository><children size='1'><child location='../one/a'/></children></repository>";
        try (var server =
                serving(Map.of("/one" + JAR_PATH, status(503), "/deeper/two" + JAR_PATH, file(jar(document))));
                var repository = repository(server, "/one/", "/deeper/two/");
                var response = repository.source(COMPOSITE).fetch()) {
            assertEquals(REWRITTEN, unpacked(response, COMPOSITE));
        }
    }

    @Test
    void namesLaterMirrorForWhatCanChangeOnly() throws Exception {
        final var files = Map.of("/two/nested/p2.index", file("version=1"), "/two" + ARTIFACT_PATH, file(CONTENT));
        final var all = new ConcurrentHashMap<>(files);
        all.put("/one/nested/p2.index", status(503));
        all.put("/one" + ARTIFACT_PATH, status(503));
        try (var server = serving(all); var repository = repository(server, "/one/", "/two/")) {
            try (var index = repository.source(INDEX).fetch()) {
                assertEquals(Optional.of("localhost:" + server.port()), index.laterMirror());
            }
            try (var artifact = repository.source(ARTIFACT, listed(repository)).fetch()) {
                assertEquals(Optional.empty(), artifact.laterMirror());
                assertEquals(CONTENT, text(artifact));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({ "SHA256, sha-256", "MD5, md5" })
    void advertisesTheListedChecksum(final DigestAlgorithm algorithm, final String name) throws Exception {
        try (var server = serving(Map.of(ARTIFACT_PATH, file(CONTENT, "Content-Type: application/x-other")));
                var repository = repository(server);
                var response = repository.source(ARTIFACT, listed(repository, name, hex(algorithm))).fetch()) {
            assertEquals(Set.of(new Digest(algorithm, hex(algorithm))), response.advertised());
            assertEquals(OptionalLong.of(CONTENT.length()), response.length());
            assertEquals(Optional.of("application/x-other"), response.contentType());
            assertEquals(CONTENT, text(response));
            assertEquals(List.of(ARTIFACT_PATH), paths(server));
        }
    }

    @Test
    void advertisesNothingWithoutChecksum() throws Exception {
        try (var server = serving(Map.of(ARTIFACT_PATH, file(CONTENT)));
                var repository = repository(server);
                var response = repository.source(ARTIFACT, listed(repository)).fetch()) {
            assertEquals(Set.of(), response.advertised());
        }
    }

    @Test
    void refusesUnreadableChecksumBeforeAnyMirrorIsAsked() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server, "/one/", "/two/")) {
            final var listed = listed(repository, "sha-256", "secret");

            final var failure =
                    assertThrows(UntrustedContentException.class, () -> repository.source(ARTIFACT, listed).fetch());

            assertEquals("The artifacts document names an unreadable digest", failure.getMessage());
            assertEquals(List.of(), server.requests());
        }
    }

    @ParameterizedTest
    @CsvSource({ "404, FillException", "500, UpstreamUnavailableException", "403, IOException" })
    void failsIfTheArtifactCannotBeFetched(final int status, final String type) throws Exception {
        try (var server = serving(Map.of(ARTIFACT_PATH, status(status))); var repository = repository(server)) {
            final var listed = listed(repository);

            final var failure = assertThrows(IOException.class, () -> repository.source(ARTIFACT, listed).fetch());

            assertEquals(type, failure.getClass().getSimpleName());
            assertEquals("localhost:" + server.port() + ": status " + status, failure.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "index", "jar", "xml", "artifact" })
    void refusesContentEncoding(final String kind) throws Exception {
        final var path = switch (kind) {
            case "index" -> "/nested/p2.index";
            case "jar" -> JAR_PATH;
            case "xml" -> XML_PATH;
            default -> ARTIFACT_PATH;
        };
        try (var server = serving(Map.of(path, file("x", "Content-Encoding: gzip")));
                var repository = repository(server)) {
            final var listed = listed(repository);
            final var source = switch (kind) {
                case "index" -> repository.source(INDEX);
                case "artifact" -> repository.source(ARTIFACT, listed);
                default -> repository.source(COMPOSITE);
            };

            final var failure = assertThrows(IOException.class, source::fetch);

            assertEquals(
                    "localhost:" + server.port() + ": status 200 with a Content-Encoding, although none was asked for",
                    failure.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "secret", "<!DOCTYPE repository><repository/>", "<repository>", "<repository/><secret/>" })
    void refusesWhatIsNoDocument(final String document) throws Exception {
        for (final var files : List.of(Map.of(JAR_PATH, file(jar(document))), Map.of(XML_PATH, file(document)))) {
            try (var server = serving(files); var repository = repository(server)) {
                final var failure = failsToRead(RefusedDocumentException.class, repository);

                final var message = String.valueOf(failure.getMessage());
                assertFalse(message.contains("secret"), message);
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = { "<secret/> | The document is not a p2 repository",
            "<repository><x:secret/></repository> | A name with a prefix, which is not read" })
    void refusesWhatIsNoRepository(final String document, final String message) throws Exception {
        try (var server = serving(Map.of(JAR_PATH, file(jar(document)))); var repository = repository(server)) {
            assertEquals(message, failsToRead(RefusedContentException.class, repository).getMessage());
        }
    }

    @Test
    void refusesJarWithoutTheEntry() throws Exception {
        try (var server = serving(Map.of(JAR_PATH, file(jar("secret.xml", DOCUMENT))));
                var repository = repository(server)) {
            assertEquals("The archive lacks the entry that was asked for",
                    failsToRead(RefusedDocumentException.class, repository).getMessage());
        }
    }

    @Test
    void refusesDamagedJarWithoutQuotingIt() throws Exception {
        final var jar = damaged(COMPOSITE.entry(), DOCUMENT);
        try (var server = serving(Map.of(JAR_PATH, file(new String(jar, ISO_8859_1))));
                var repository = repository(server)) {
            assertEquals("localhost:" + server.port() + ": a damaged archive",
                    failsToRead(RefusedContentException.class, repository).getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "inside the entry", "after the entry", "inside the XML" })
    void leavesBrokenBodyAsItIs(final String where) throws Exception {
        final var xml = "inside the XML".equals(where);
        final var body = xml ? DOCUMENT : jar(DOCUMENT);
        final var sent = "after the entry".equals(where) ? body.length() - 10 : 45;
        try (var server = TestUpstream.byHead((head, out) -> {
            if (xml && JAR_PATH.equals(requested(head))) {
                TestUpstream.send(out, status(404));
                return;
            }
            TestUpstream.send(out,
                    TestUpstream.response(200, body.substring(0, sent), "Content-Length: " + body.length()));
            out.close();
        }); var repository = repository(server)) {
            failsToRead(BrokenBodyException.class, repository);
            // The XML was asked for only after the 404 of the JAR: nothing follows a broken body.
            assertEquals(xml ? 2 : 1, server.requests().size());
        }
    }

    @Test
    void passesUnavailableMirrorsOnUnwrapped() throws Exception {
        try (var server = serving(Map.of(JAR_PATH, status(503))); var repository = repository(server)) {
            assertThrows(UpstreamUnavailableException.class, () -> repository.source(COMPOSITE).fetch());
        }
    }

    @Test
    void takesMirrorThatCannotGiveTheXmlForUnavailable() throws Exception {
        final var files = Map.of("/one" + JAR_PATH, status(404), "/one" + XML_PATH, status(503), "/two" + JAR_PATH,
                file(jar(DOCUMENT)));
        try (var server = serving(files);
                var both = repository(server, "/one/", "/two/");
                var one = repository(server, "/one/")) {
            try (var response = both.source(COMPOSITE).fetch()) {
                assertEquals(REWRITTEN, unpacked(response, COMPOSITE));
            }
            assertEquals(List.of("/one" + JAR_PATH, "/one" + XML_PATH, "/two" + JAR_PATH), paths(server));
            assertThrows(UpstreamUnavailableException.class, () -> one.source(COMPOSITE).fetch());
        }
    }

    /** The first mirror's 404 is remembered for a minute, one of a later mirror is not. */
    @ParameterizedTest
    @CsvSource({ "404, 2", "503, 6" })
    void remembersOnlyWhatTheFirstMirrorLacks(final int first, final int requests, @TempDir final Path root)
            throws Exception {
        final var fills = TestFills.open(root);
        try (var server = serving(Map.of("/one" + JAR_PATH, status(first)));
                var repository = repository(server, "/one/", "/two/")) {
            for (var i = 0; i < 2; i++) {
                final var refusal =
                        TestFills.refusal(fills, repository.resource(COMPOSITE), repository.source(COMPOSITE));
                assertEquals(FillException.Reason.NOT_FOUND, refusal.reason());
            }
            assertEquals(requests, server.requests().size());
        }
    }

    @Test
    void failsAtDocumentThatIsPackedLargerThanAllowed() throws Exception {
        // The document fits, the archive around it does not.
        try (var server = serving(Map.of(XML_PATH, file("<repository/>")));
                var repository = repository(server, 100, (document, what) -> {
                })) {
            assertEquals("The packed archive is larger than allowed",
                    failsToRead(RefusedContentException.class, repository).getMessage());
        }
    }

    @Test
    void tellsTheListenerWhatWasLeftOut() throws Exception {
        final var reports = new ArrayList<Map.Entry<ResourceKey, String>>();
        final var document =
                "<repository><references><repository uri='https://elsewhere.example/p2'/></references></repository>";
        try (var server = serving(Map.of(JAR_PATH, file(jar(document))));
                var repository = repository(server, 1000, (key, what) -> reports.add(Map.entry(key, what)));
                var response = repository.source(COMPOSITE).fetch()) {
            response.body().readAllBytes();

            assertEquals(List.of(Map.entry(repository.resource(COMPOSITE).key(), "a reference to elsewhere.example")),
                    reports);
        }
    }

    /** The body never ends, so that the server only gets past it once the connection is gone. */
    @ParameterizedTest
    @CsvSource({ "index, /nested/p2.index, identity", "jar, /compositeContent.jar, identity",
            "xml, /compositeContent.xml, identity", "artifact, " + ARTIFACT_PATH + ", identity",
            "index, /nested/p2.index, gzip", "jar, /compositeContent.jar, gzip",
            "artifact, " + ARTIFACT_PATH + ", gzip", "listener, /compositeContent.xml, identity" })
    void closesTheAnswerWithoutReadingOn(final String kind, final String trickled, final String encoding)
            throws Exception {
        final var gone = new CountDownLatch(1);
        final var listener = "listener".equals(kind);
        final var start = listener ? "<repository><references><repository uri='https://elsewhere.example/'/>" : "";
        try (var server = TestUpstream.byHead((head, out) -> {
            if (!requested(head).equals(trickled)) {
                TestUpstream.send(out, status(404));
                return;
            }
            try {
                TestUpstream.trickle(out,
                        TestUpstream.response(200, start, "Content-Length: 60000", "Content-Encoding: " + encoding),
                        " ".repeat(100), Duration.ofMillis(10));
            } finally {
                gone.countDown();
            }
        }); var repository = repository(server, 100_000, (document, what) -> {
            throw new IllegalStateException("the listener failed");
        })) {
            final var listed = listed(repository);
            final var source = switch (kind) {
                case "index" -> repository.source(INDEX);
                case "artifact" -> repository.source(ARTIFACT, listed);
                default -> repository.source(COMPOSITE);
            };

            if ("gzip".equals(encoding)) {
                assertThrows(IOException.class, source::fetch);
            } else {
                try (var response = source.fetch()) {
                    if (listener) {
                        assertThrows(IllegalStateException.class, () -> response.body().readAllBytes());
                    }
                }
            }

            assertTrue(gone.await(10, TimeUnit.SECONDS), "the connection is still open");
        }
    }

    /** An interrupt is nucleus ending the download, so it must not look like a failure that a stale copy covers. */
    @ParameterizedTest
    @ValueSource(strings = { "index", "jar", "xml", "artifact" })
    void interruptEndsReadAsItself(final String kind) throws Exception {
        final var start = switch (kind) {
            case "jar" -> jar(DOCUMENT).substring(0, 45);
            case "xml" -> "<repository>";
            default -> "x";
        };
        try (var server = TestUpstream.byHead((head, out) -> TestUpstream.send(out,
                "xml".equals(kind) && JAR_PATH.equals(requested(head)) ? status(404)
                        : TestUpstream.response(200, start, "Content-Length: 1000")));
                var repository = repository(server)) {
            final var listed = listed(repository);
            final var source = switch (kind) {
                case "index" -> repository.source(INDEX);
                case "artifact" -> repository.source(ARTIFACT, listed);
                default -> repository.source(COMPOSITE);
            };
            final var fetched = new CountDownLatch(1);
            final var read = new InterruptedRead(() -> {
                try (var response = source.fetch()) {
                    fetched.countDown();
                    response.body().readAllBytes();
                }
            });

            assertTrue(fetched.await(10, TimeUnit.SECONDS));
            read.interrupt();
        }
    }
}
