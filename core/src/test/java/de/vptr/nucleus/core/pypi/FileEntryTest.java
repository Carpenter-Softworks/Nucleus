package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.parse.JsonObjects.nextName;
import static de.vptr.nucleus.core.pypi.Pages.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.parse.JsonObjects;

class FileEntryTest {

    private static final String MD5 = "1".repeat(32);
    private static final String SHA1 = "2".repeat(40);
    private static final String SHA256 = "3".repeat(64);
    private static final String SHA384 = "4".repeat(96);
    private static final String SHA512 = "5".repeat(128);

    @Test
    void takesEveryKnownDigestFromTheWeakestToTheStrongest() throws IOException {
        final var file = entry("\"hashes\":{\"sha512\":\"" + SHA512 + "\",\"MD5\":\"" + MD5 + "\",\"SHA-256\":\""
                + SHA256 + "\",\"blake2b_256\":\"zz\",\"sha384\":\"" + SHA384 + "\",\"sha1\":\"" + SHA1 + "\"}");
        assertEquals(List.of(new Digest(DigestAlgorithm.MD5, MD5), new Digest(DigestAlgorithm.SHA1, SHA1),
                new Digest(DigestAlgorithm.SHA256, SHA256), new Digest(DigestAlgorithm.SHA384, SHA384),
                new Digest(DigestAlgorithm.SHA512, SHA512)), List.copyOf(file.digests()));
        assertThrows(UnsupportedOperationException.class, () -> file.digests().removeFirst());
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"ab\"", "\"\"", "\"xy\"", "1", "null", "true", "{\"a\":\"b\"}", "[\"a\"]" })
    void trustsNoDigestOfSetWithWrongValue(final String value) throws IOException {
        final var hashes = "{\"md5\":\"" + MD5 + "\",\"sha256\":" + value + "}";
        final var file = entry("\"hashes\":" + hashes + ",\"core-metadata\":" + hashes);
        assertEquals(List.of(), List.copyOf(file.digests()));
        assertEquals(List.of(), List.copyOf(file.metadataDigests()));
    }

    @Test
    void takesTheLastOfTwoEqualNamesInTheHashes() throws IOException {
        final var file =
                entry("\"hashes\":{\"md5\":\"x\",\"md5\":\"" + MD5 + "\",\"sha1\":\"" + SHA1 + "\",\"SHA1\":null}");
        assertEquals(List.of(), List.copyOf(file.digests()));
        assertEquals(List.of(new Digest(DigestAlgorithm.MD5, MD5)),
                List.copyOf(entry("\"hashes\":{\"md5\":\"x\",\"md5\":\"" + MD5 + "\"}").digests()));
    }

    @ParameterizedTest
    @ValueSource(strings = { "1", "null", "\"a\"", "true", "[{\"md5\":\"x\"}]", "{}", "{\"blake2b_256\":\"ab\"}" })
    void replacesEarlierHashesEntirely(final String later) throws IOException {
        final var file = entry("\"hashes\":{\"md5\":\"" + MD5 + "\"},\"hashes\":" + later);
        assertEquals(List.of(), List.copyOf(file.digests()));
    }

    @ParameterizedTest
    @ValueSource(strings = { "true", "false", "null", "\"sha256=x\"", "[{}]", "{}" })
    void takesNoMetadataDigestsButFromAnObject(final String value) throws IOException {
        final var file =
                entry("\"dist-info-metadata\":{\"md5\":\"" + MD5 + "\"},\"core-metadata\":" + value + ",\"size\":1");
        assertEquals(List.of(), List.copyOf(file.metadataDigests()));
    }

    @Test
    void readsTheLegacyKeyOnlyWithoutTheCurrentOne() throws IOException {
        final var expected = List.of(new Digest(DigestAlgorithm.MD5, MD5));
        final var legacy = "\"dist-info-metadata\":{\"md5\":\"" + MD5 + "\"}";
        assertEquals(expected, List.copyOf(entry(legacy).metadataDigests()));
        assertEquals(expected, List.copyOf(
                entry("\"core-metadata\":{\"md5\":\"" + MD5 + "\"},\"dist-info-metadata\":false").metadataDigests()));
        assertEquals(List.of(),
                List.copyOf(entry("\"data-dist-info-metadata\":{\"md5\":\"" + MD5 + "\"}").metadataDigests()));
    }

    @Test
    void takesTheStringsForTheHtmlPage() throws IOException {
        final var file = entry("\"url\":\"../a\",\"requires-python\":\">=3\",\"yanked\":\"why\",\"gpg-sig\":true,"
                + "\"provenance\":\"p\"");
        assertEquals(Optional.of("../a"), file.url());
        assertEquals(Optional.of(">=3"), file.requiresPython());
        assertEquals(Optional.of("why"), file.yanked());
        assertEquals(Optional.of("true"), file.gpgSig());
        assertEquals(Optional.of("p"), file.provenance());
        final var other = entry("\"yanked\":true,\"gpg-sig\":false");
        assertEquals(Optional.of(""), other.yanked());
        assertEquals(Optional.of("false"), other.gpgSig());
    }

    @ParameterizedTest
    @ValueSource(strings = { "false", "null", "1", "[\"a\"]", "{\"a\":\"b\"}" })
    void takesNothingOfAnotherType(final String value) throws IOException {
        final var file = entry(
                "\"url\":\"a\",\"requires-python\":\"a\",\"yanked\":true,\"provenance\":\"a\"," + "\"url\":" + value
                        + ",\"requires-python\":" + value + ",\"yanked\":" + value + ",\"provenance\":" + value);
        assertEquals(Optional.empty(), file.url());
        assertEquals(Optional.empty(), file.requiresPython());
        assertEquals(Optional.empty(), file.yanked());
        assertEquals(Optional.empty(), file.provenance());
    }

    @Test
    void takesEmptyReasonAsNotYanked() throws IOException {
        assertEquals(Optional.empty(), entry("\"yanked\":true,\"yanked\":\"\"").yanked());
    }

    @ParameterizedTest
    @ValueSource(strings = { "null", "1", "\"true\"", "[true]", "{\"a\":true}" })
    void takesOnlyBooleanAsSignature(final String value) throws IOException {
        assertEquals(Optional.empty(), entry("\"gpg-sig\":true,\"gpg-sig\":" + value).gpgSig());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = { "\"filename\":\"a,b\",\"filename\":\"A+1!b_-.whl\"|A+1!b_-.whl", "\"filename\":\"_a\"|_a" })
    void keepsFileNameInTheGrammar(final String members, final String filename) throws IOException {
        assertEquals(Optional.of(filename), built(members).map(FileEntry::filename));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "\"filename\":1", "\"filename\":\"a/b\"", "\"filename\":\".a\"",
            "\"filename\":\"a.metadata\"", "\"filename\":\"a\",\"filename\":\"a b\"",
            "\"filename\":\"a\",\"filename\":{}" })
    void buildsNothingWithoutFileNameInTheGrammar(final String members) throws IOException {
        assertEquals(Optional.empty(), built(members));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|',
            value = { "../a%2Bb.whl | https://example.org/simple/a%2Bb.whl",
                    "a.whl#sha256=00 | https://example.org/simple/demo/a.whl",
                    "https://files.example.org/a.whl#x | https://files.example.org/a.whl",
                    "a.whl? | https://example.org/simple/demo/a.whl?",
                    "a.whl?#x | https://example.org/simple/demo/a.whl?", "mailto:x | mailto:x" })
    void resolvesItsLinkAgainstThePage(final String url, final String link) throws IOException {
        assertEquals(Optional.of(URI.create(link)), linkOf("\"url\":\"" + url + "\""));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"size\":1", "\"url\":1", "\"url\":\"https://secret %\"" })
    void hasNoLinkWithoutUrl(final String member) throws IOException {
        assertEquals(Optional.empty(), linkOf(member));
    }

    @Test
    void resolvesNoLinkAboveTheLimit() throws IOException {
        final var longest = "a".repeat(8192);

        assertEquals(Optional.of(URI.create("https://example.org/simple/demo/" + longest)),
                linkOf("\"url\":\"" + longest + "\""));
        assertEquals(Optional.empty(), linkOf("\"url\":\"" + longest + "a\""));
    }

    private static Optional<URI> linkOf(final String member) throws IOException {
        return entry(member).link(URI.create("https://example.org/simple/demo/"));
    }

    private static FileEntry entry(final String members) throws IOException {
        return built("\"filename\":\"a.whl\"," + members).orElseThrow();
    }

    private static Optional<FileEntry> built(final String members) throws IOException {
        return JsonObjects.read(stream("{" + members + "}"), parser -> {
            final var builder = new FileEntry.Builder();
            for (var name = nextName(parser); name != null; name = nextName(parser)) {
                builder.member(name, parser);
                parser.skipChildren();
            }
            return builder.build();
        });
    }
}
