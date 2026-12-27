package de.vptr.nucleus.core.p2;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

class ListedArtifactTest {

    private static final P2File.Artifact ARTIFACT =
            new P2File.Artifact(P2File.Artifact.Kind.PLUGIN, "a.b", "1.2.3.v4", "");
    private static final String KEY = "classifier='osgi.bundle' id='a.b' version='1.2.3.v4'";
    private static final String SHA512 = "download.checksum.sha-512";
    private static final String SHA256 = "download.checksum.sha-256";
    private static final String SHA1 = "download.checksum.sha-1";
    private static final String MD5 = "download.checksum.md5";
    private static final String OLD_MD5 = "download.md5";
    private static final String HEX512 = "5".repeat(128);
    private static final String HEX256 = "a".repeat(64);
    private static final String HEX1 = "1".repeat(40);
    private static final String HEX_MD5 = "d".repeat(32);
    private static final Digest DIGEST256 = new Digest(DigestAlgorithm.SHA256, HEX256);

    @Test
    void readsDocumentOfEachKind() throws IOException {
        for (final var kind : P2File.Artifact.Kind.values()) {
            final var artifact = new P2File.Artifact(kind, "org.eclipse.ant.ui", "3.11.0.v20261013-1532", "");
            final var document = """
                    <?xml version='1.0' encoding='UTF-8'?>
                    <?artifactRepository version='1.1.0'?>
                    <repository name='n' type='t' version='1.0.0'>
                      <properties size='1'><property name='p2.timestamp' value='1796268143833'/></properties>
                      <mappings size='1'><rule filter='f' output='o'/></mappings>
                      <artifacts size='2'>
                        <artifact classifier='other' id='x' version='1.0.0'/>
                        <artifact classifier='%s' id='org.eclipse.ant.ui' version='3.11.0.v20261013-1532'>
                          <properties size='3'>
                            <property name='download.size' value='1196146'/>
                            <property name='download.checksum.sha-512' value='%s'/>
                            <property name='download.checksum.sha-256' value='%s'/>
                          </properties>
                          <repositoryProperties size='1'><property name='r' value='v'/></repositoryProperties>
                        </artifact>
                      </artifacts>
                    </repository>
                    """.formatted(kind.classifier(), HEX512, HEX256);
            assertEquals(Set.of(DIGEST256, new Digest(DigestAlgorithm.SHA512, HEX512)),
                    parse(document, artifact).orElseThrow().digests());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "<artifact/>", "<other " + KEY + "/>",
            "<artifact classifier='binary' id='a.b' version='1.2.3.v4'/>",
            "<artifact classifier='osgi.bundle' id='a.c' version='1.2.3.v4'/>",
            "<artifact classifier='osgi.bundle' id='a.b' version='1.2.3'/>", "<artifact id='a.b' version='1.2.3.v4'/>",
            "<artifact classifier='osgi.bundle' version='1.2.3.v4'/>", "<artifact classifier='osgi.bundle' id='a.b'/>",
            "<artifact x:classifier='osgi.bundle' id='a.b' version='1.2.3.v4'/>",
            "<artifact classifier='osgi.bundle' x:id='a.b' version='1.2.3.v4'/>",
            "<artifact classifier='osgi.bundle' id='a.b' x:version='1.2.3.v4'/>" })
    void notListed(final String artifacts) throws IOException {
        assertEquals(Optional.empty(), find(artifacts));
    }

    @Test
    void trimsTheAttributesOfTheArtifact() throws IOException {
        assertEquals(Optional.of(new ListedArtifact(Map.of())),
                find("<artifact classifier=' osgi.bundle ' id=' a.b ' version=' 1.2.3.v4 '/>"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "<processing size='1'><step id='s' required='true'/></processing>",
            "<properties><property name='format' value='packed'/></properties>",
            "<properties><property name=' format ' value=' packed '/></properties>",
            "<properties><property name='format' value='zip'/><property name='format' value='packed'/></properties>" })
    void passesOverPackedFiles(final String content) throws IOException {
        final var packed = artifact(content + properties(SHA1, HEX1));
        assertEquals(Optional.empty(), find(packed));
        assertEquals(found(SHA256, HEX256), find(packed + artifact(properties(SHA256, HEX256))));
    }

    @ParameterizedTest
    @ValueSource(strings = { "<processing size='0'/>", "<processing></processing>", "<step/>",
            "<processing><other><step/></other></processing>", "<other><step/></other>",
            "<repositoryProperties><property name='format' value='packed'/></repositoryProperties>",
            "<properties><property name='format' value=''/></properties>",
            "<properties><property name='format' value='zip'/></properties>",
            "<properties><property name='format' value='Packed'/></properties>",
            "<properties><property name='format' value='packed'/><property name='format' value='zip'/></properties>" })
    void countsUnpackedFiles(final String content) throws IOException {
        assertEquals(found(SHA256, HEX256), find(artifact(content + properties(SHA256, HEX256))));
    }

    @Test
    void keepsNoOtherProperty() throws IOException {
        assertEquals(found(SHA256, HEX256), find(artifact(properties("download.size", "1", SHA256, HEX256))));
    }

    @Test
    void takesTheFirstThatCounts() throws IOException {
        assertEquals(found(SHA256, HEX256),
                find(artifact(properties(SHA256, HEX256)) + artifact(properties(SHA1, HEX1))));
    }

    @Test
    void readsOnlyThePropertiesDirectlyInside() throws IOException {
        final var other = "<repositoryProperties>" + property(SHA512, HEX512) + "</repositoryProperties>";
        final var nested = "<properties><other>" + property(SHA512, HEX512) + "</other><other/>" + "<property name='"
                + SHA256 + "' value='" + HEX256 + "'>" + property(SHA512, HEX512) + "</property></properties>";
        assertEquals(found(SHA256, HEX256), find(artifact(other + nested + other + property(SHA512, HEX512))));
    }

    @Test
    void lastOfEqualNamesWins() throws IOException {
        assertEquals(found(SHA256, HEX256), find(artifact(properties(SHA256, "old", SHA256, HEX256))));
    }

    @Test
    void passesOverPropertiesWithoutNameOrValue() throws IOException {
        assertEquals(found(SHA256, HEX256),
                find(artifact("<properties>" + property(SHA256, HEX256) + "<property name='" + SHA256
                        + "'/><property value='v'/><property/>"
                        + "<property x:name='n' value='v'/><property name='n' x:value='v'/></properties>")));
    }

    @Test
    void trimsNamesAndValues() throws IOException {
        assertEquals(found(SHA256, HEX256), find(artifact(properties(" " + SHA256 + " ", " " + HEX256 + " "))));
    }

    @ParameterizedTest
    @CsvSource({ "SHA256, download.checksum.sha-256, download.checksum.sha-1",
            "SHA512, download.checksum.sha-512, download.checksum.sha-1",
            "SHA256, download.checksum.sha-256, download.checksum.md5",
            "SHA1, download.checksum.sha-1, download.checksum.md5", "SHA1, download.checksum.sha-1, download.md5",
            "MD5, download.checksum.md5, download.md5" })
    void strongerValueLeavesTheWeakerUnread(final DigestAlgorithm algorithm, final String stronger, final String weaker)
            throws IOException {
        final var hex = "A".repeat(2 * algorithm.newMessageDigest().getDigestLength());
        assertEquals(Set.of(new Digest(algorithm, hex)), digests(weaker, "unreadable", stronger, hex));
    }

    @Test
    void takesEachValueAlone() throws IOException {
        assertEquals(Set.of(DIGEST256), digests(SHA256, HEX256));
        assertEquals(Set.of(new Digest(DigestAlgorithm.SHA512, HEX512)), digests(SHA512, HEX512));
        assertEquals(Set.of(new Digest(DigestAlgorithm.SHA1, HEX1)), digests(SHA1, HEX1));
        assertEquals(Set.of(new Digest(DigestAlgorithm.MD5, HEX_MD5)), digests(MD5, HEX_MD5));
        assertEquals(Set.of(new Digest(DigestAlgorithm.MD5, HEX_MD5)), digests(OLD_MD5, HEX_MD5));
    }

    @Test
    void namesNoDigest() throws IOException {
        assertEquals(Set.of(), digests("download.size", "1", "artifact.checksum.sha-256", HEX256,
                "download.checksum.SHA-256", HEX256, "download.checksum.sha-384", "0".repeat(96)));
        assertEquals(Set.of(), find(artifact("")).orElseThrow().digests());
    }

    @ParameterizedTest
    @ValueSource(strings = { SHA512, SHA256, SHA1, MD5, OLD_MD5 })
    void refusesUnreadableValues(final String name) throws IOException {
        for (final var value : new String[] { "", "secret", "ab", "g".repeat(64), "a".repeat(63) }) {
            final var listed = find(artifact(properties(name, value))).orElseThrow();
            final var refusal = assertThrows(UntrustedContentException.class, () -> listed.digests(), value);
            assertEquals("The artifacts document names an unreadable digest", refusal.getMessage());
        }
    }

    @Test
    void refusesUnreadableValueBesideReadableOne() throws IOException {
        final var listed = find(artifact(properties(SHA256, HEX256, SHA512, HEX256))).orElseThrow();
        assertThrows(UntrustedContentException.class, () -> listed.digests());
    }

    @ParameterizedTest
    @ValueSource(strings = { "</artifact><artifact", "</artifact></artifacts>", "<properties>", "" })
    void refusesDocumentThatBreaksOff(final String end) {
        final var document = "<repository><artifacts><artifact " + KEY + ">" + end;
        assertThrows(RefusedDocumentException.class, () -> parse(document, ARTIFACT));
    }

    private static Set<Digest> digests(final String... namesAndValues) throws IOException {
        return find(artifact(properties(namesAndValues))).orElseThrow().digests();
    }

    private static Optional<ListedArtifact> found(final String name, final String value) {
        return Optional.of(new ListedArtifact(Map.of(name, value)));
    }

    private static String artifact(final String content) {
        return "<artifact " + KEY + ">" + content + "</artifact>";
    }

    private static String properties(final String... namesAndValues) {
        final var properties = new StringBuilder("<properties>");
        for (var i = 0; i < namesAndValues.length; i += 2) {
            properties.append(property(namesAndValues[i], namesAndValues[i + 1]));
        }
        return properties.append("</properties>").toString();
    }

    private static String property(final String name, final String value) {
        return "<property name='" + name + "' value='" + value + "'/>";
    }

    private static Optional<ListedArtifact> find(final String artifacts) throws IOException {
        return parse("<repository><artifacts>" + artifacts + "</artifacts></repository>", ARTIFACT);
    }

    private static Optional<ListedArtifact> parse(final String document, final P2File.Artifact artifact)
            throws IOException {
        return Parsers.xml(new ByteArrayInputStream(document.getBytes(UTF_8)),
                reader -> ListedArtifact.find(reader, artifact));
    }
}
