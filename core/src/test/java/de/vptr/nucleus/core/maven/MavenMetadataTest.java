package de.vptr.nucleus.core.maven;

import static de.vptr.nucleus.core.maven.MavenRepositoryTest.METADATA;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.assertFails;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.hex;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.paths;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.repository;
import static de.vptr.nucleus.core.maven.MavenRepositoryTest.text;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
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

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.upstream.TestUpstream;
import de.vptr.nucleus.core.upstream.UpstreamClient;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

/** How the metadata of a Maven repository is cached and fetched. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MavenMetadataTest {

    static final String DOCUMENT = "<?xml version=\"1.0\"?>\n<metadata><groupId>g</groupId></metadata>\n";
    /** The most that metadata may hold. Written out here because the number is part of the contract. */
    private static final int LARGEST = 1 << 20;

    @ParameterizedTest
    @ValueSource(strings = { "", ".md5", ".sha1", ".sha256", ".sha384", ".sha512" })
    void cachesMetadataAndItsChecksumFilesAsOneResource(final String suffix) throws Exception {
        final var freshness = new Freshness(Duration.ofHours(1), Duration.ofDays(1), true);
        try (var server = serving(Map.of()); var repository = repository(server, freshness)) {
            final var resource = repository.resource(new MavenFile(METADATA + suffix));

            assertEquals(repository.resource(new MavenFile(METADATA)), resource);
            assertEquals(METADATA, resource.key().path());
            assertEquals(Optional.of(freshness), resource.freshness());
            assertEquals(Verification.CORRUPTION_CHECKED, resource.minimum());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", ".sha1", ".sha256" })
    void fetchesMetadataAndItsSha1(final String suffix) throws Exception {
        try (var server = serving(Map.of("/" + METADATA, file(DOCUMENT, "Content-Type: text/xml"),
                "/" + METADATA + ".sha1", file(hex("SHA-1", DOCUMENT))));
                var repository = repository(server);
                var response = repository.source(new MavenFile(METADATA + suffix)).fetch()) {
            assertEquals(Set.of(new Digest(DigestAlgorithm.SHA1, hex("SHA-1", DOCUMENT))), response.advertised());
            assertEquals(OptionalLong.empty(), response.length());
            assertEquals(Optional.of("text/xml"), response.contentType());
            assertEquals(Optional.empty(), response.laterMirror());
            assertEquals(DOCUMENT, text(response));
            assertEquals(List.of("/" + METADATA, "/" + METADATA + ".sha1"), paths(server));
        }
    }

    /** The server has no SHA-1 for a status of 404, and nothing readable for a web page. */
    @ParameterizedTest
    @CsvSource({ "404, ''", "200, <html></html>" })
    void takesMd5OfMetadataWithoutReadableSha1(final int status, final String body) throws Exception {
        final var sha1 = TestUpstream.response(status, body, "Content-Length: " + body.length());
        try (var server = serving(Map.of("/" + METADATA, file(DOCUMENT), "/" + METADATA + ".sha1", sha1,
                "/" + METADATA + ".md5", file(hex("MD5", DOCUMENT))));
                var repository = repository(server);
                var response = repository.source(new MavenFile(METADATA)).fetch()) {
            assertEquals(Set.of(new Digest(DigestAlgorithm.MD5, hex("MD5", DOCUMENT))), response.advertised());
            assertEquals(List.of("/" + METADATA, "/" + METADATA + ".sha1", "/" + METADATA + ".md5"), paths(server));
        }
    }

    @Test
    void advertisesNothingForMetadataWithoutChecksumFile() throws Exception {
        try (var server = serving(Map.of("/" + METADATA, file(DOCUMENT)));
                var repository = repository(server);
                var response = repository.source(new MavenFile(METADATA)).fetch()) {
            assertEquals(Set.of(), response.advertised());
            assertEquals(List.of("/" + METADATA, "/" + METADATA + ".sha1", "/" + METADATA + ".md5"), paths(server));
        }
    }

    @Test
    void doesNotAnswerFailedSha1OfMetadataWithMd5() throws Exception {
        try (var server = serving(Map.of("/" + METADATA, file(DOCUMENT), "/" + METADATA + ".sha1", status(503),
                "/" + METADATA + ".md5", file(hex("MD5", DOCUMENT)))); var repository = repository(server)) {
            assertThrows(UpstreamUnavailableException.class, () -> repository.source(new MavenFile(METADATA)).fetch());

            assertEquals(List.of("/" + METADATA, "/" + METADATA + ".sha1"), paths(server));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "<html><body><br></body></html>", "<!DOCTYPE html><html></html>", "<metadata><groupId>",
            "<metadata></metadata><metadata/>", "" })
    void refusesDocumentThatCannotBeReadAsMetadata(final String body) throws Exception {
        try (var server = serving(Map.of("/" + METADATA, file(body))); var repository = repository(server)) {
            final var failure = assertFails(RefusedContentException.class, ": not the metadata that was asked for",
                    server, repository, new MavenFile(METADATA));

            assertInstanceOf(RefusedDocumentException.class, failure.getCause());
            assertEquals(List.of("/" + METADATA), paths(server));
        }
    }

    /** The reader does not handle namespaces, so a prefix is part of the name. */
    @ParameterizedTest
    @ValueSource(strings = { "<html></html>", "<project><metadata/></project>", "<m:metadata xmlns:m=\"urn:m\"/>" })
    void refusesDocumentWithAnotherRoot(final String body) throws Exception {
        try (var server = serving(Map.of("/" + METADATA, file(body))); var repository = repository(server)) {
            final var failure = assertFails(RefusedContentException.class, ": not the metadata that was asked for",
                    server, repository, new MavenFile(METADATA));

            assertNull(failure.getCause());
            assertEquals(List.of("/" + METADATA), paths(server));
        }
    }

    /**
     * The limit on artifacts, 1 byte here, is none for metadata. Its own is no more than a small body, for which a
     * mirror gets a minute and not the time of a fill.
     */
    @Test
    void limitsMetadata() throws Exception {
        assertTrue(LARGEST <= UpstreamClient.SMALL_BODY);
        final var largest = "<metadata/>" + " ".repeat(LARGEST - "<metadata/>".length());
        try (var server = serving(Map.of("/" + METADATA, file(largest), "/g/maven-metadata.xml", file(largest + " ")));
                var repository = repository(server, 1)) {
            try (var response = repository.source(new MavenFile(METADATA)).fetch()) {
                assertEquals(largest, text(response));
            }
            assertFails(IOException.class, ": a body larger than allowed", server, repository,
                    new MavenFile("g/maven-metadata.xml"));
        }
    }

    @Test
    void namesLaterMirrorThatSentMetadata() throws Exception {
        try (var server = serving(Map.of("/one/" + METADATA, status(503), "/two/" + METADATA, file(DOCUMENT),
                "/two/" + METADATA + ".sha1", file(hex("SHA-1", DOCUMENT))));
                var repository = repository(server, 1000, "/one/", "/two/");
                var response = repository.source(new MavenFile(METADATA)).fetch()) {
            assertEquals(Optional.of("localhost:" + server.port()), response.laterMirror());
            assertEquals(List.of("/one/" + METADATA, "/two/" + METADATA, "/two/" + METADATA + ".sha1"), paths(server));
        }
    }

    @Test
    void reportsMetadataThatTheFirstMirrorDoesNotHave() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server, 1000, "/one/", "/two/")) {
            final var failure =
                    assertFails(FillException.class, ": status 404", server, repository, new MavenFile(METADATA));

            assertEquals(FillException.Reason.NOT_FOUND, failure.reason());
            assertEquals(List.of("/one/" + METADATA), paths(server));
        }
    }
}
