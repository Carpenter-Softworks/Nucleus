package de.vptr.nucleus.core.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.DigestAlgorithm;

class MavenFileTest {

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = { "g/a/1/a-1.jar, none, false", "com/example/a/1.0/a-1.0.pom, none, false",
            "g/a/1/a-1-sources.jar, none, false", "g/a/1/a-1.tar.gz, none, false", "g/a/1/a-1-x, none, false",
            "g/a/1/a-1.jar.md5, MD5, false", "g/a/1/a-1.jar.sha1, SHA1, false", "g/a/1/a-1.jar.sha256, SHA256, false",
            "g/a/1/a-1.jar.sha512, SHA512, false", "g/a/1/a-1.jar.sha384, SHA384, false",
            "g/a/1/a-1.jar.SHA1, SHA1, false", "g/a/1/a-1.jar.asc, none, true", "g/a/1/a-1.jar.asc.sha1, SHA1, false",
            "g/a/1/a-1.jar.sha1.asc, none, true", "g/a/1-SNAPSHOT-2/a-1-SNAPSHOT-2.jar, none, false",
            "g/SNAPSHOT/1/SNAPSHOT-1.jar, none, false", "g/a/1/a-1.sha1, SHA1, false",
            "g/a/1/a-1-20261226.101500-3.jar, none, false", "g/a/1-SNAPSHOT/a-1-20260101.120000-1.jar, none, false",
            "com/example/app/1.0-SNAPSHOT/app-1.0-20261226.101500-3.jar, none, false",
            "com/example/app/1.0-SNAPSHOT/app-1.0-20261226.101500-12.pom, none, false",
            "com/example/app/1.0-SNAPSHOT/app-1.0-20261226.101500-3-sources.jar, none, false",
            "com/example/app/1.0-SNAPSHOT/app-1.0-20261226.101500-3.jar.sha1, SHA1, false",
            "com/example/app/1.0-SNAPSHOT/app-1.0-20261226.101500-3.jar.asc, none, true",
            "com/example/app/SNAPSHOT/app-20261226.101500-3.jar, none, false" })
    void servesFileOfReleaseOrSnapshot(final String path, final DigestAlgorithm checksum, final boolean signature) {
        final var file = MavenFile.of(path).orElseThrow();

        assertEquals(path, file.path());
        assertEquals(Optional.ofNullable(checksum), file.checksum());
        assertEquals(signature, file.signature());
        assertFalse(file.metadata());
        assertEquals(Optional.empty(), file.computedChecksum());
    }

    @ParameterizedTest
    @CsvSource(nullValues = "none",
            value = { "g/maven-metadata.xml, none", "g/a/maven-metadata.xml, none",
                    "g/a/1-SNAPSHOT/maven-metadata.xml, none", "com/example/maven/metadata/maven-metadata.xml, none",
                    "g/maven-metadata.xml.md5, MD5", "g/a/maven-metadata.xml.sha1, SHA1",
                    "g/a/1-SNAPSHOT/maven-metadata.xml.sha256, SHA256", "g/a/maven-metadata.xml.sha384, SHA384",
                    "com/example/maven/metadata/maven-metadata.xml.sha512, SHA512" })
    void servesMetadataInEveryDirectory(final String path, final DigestAlgorithm computed) {
        final var file = MavenFile.of(path).orElseThrow();

        assertTrue(file.metadata());
        assertEquals(Optional.ofNullable(computed), file.computedChecksum());
        assertEquals(path.substring(0, path.indexOf(".xml") + 4), file.contentPath());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "a-1.jar", "a/1/a-1.jar", "g/a/1/a-1.jar/", "g/a/1/", "g/a/1/a-1", "g/a/1/a-1.",
            "g/a/1/a-1-", "g/a/1/a-1_x", "g/a/1/a-10.jar", "g/a/1/b-1.jar", "g/a/1/a-2.jar", "g/a/1/a.jar",
            "maven-metadata.xml", "maven-metadata.xml.sha1", "g/a/maven-metadata.xml.asc",
            "g/a/maven-metadata.xml.sha1.sha1", "g/a/maven-metadata.xml.sha1.asc", "g/a/maven-metadata.xml.SHA1",
            "g/a/maven-metadata.xml.sha-1", "g/a/maven-metadata.xml.", "g/a/maven-metadata.xml-1.jar",
            "g/a/maven-metadata-central.xml", "g/a/1-SNAPSHOT/a-1-SNAPSHOT.jar", "g/a/1-snapshot/a-1-snapshot.jar",
            "g/a/1-SNAPSHOT/a-1-SNAPSHOT.pom", "g/a/1-snapshot/a-1-20261226.101500-3.jar",
            "g/a/1-Snapshot/a-1-20261226.101500-3.jar", "g/a/1SNAPSHOT/a-1-20261226.101500-3.jar",
            "g/a/1.SNAPSHOT/a-1.20261226.101500-3.jar", "a/SNAPSHOT/a-20261226.101500-3.jar",
            "g/a/2/a-1-20261226.101500-3.jar", "g/a/1-SNAPSHOT/a-1-2026122.101500-3.jar",
            "g/a/1-SNAPSHOT/a-1-202612260.101500-3.jar", "g/a/1-SNAPSHOT/a-1-20261226.10150-3.jar",
            "g/a/1-SNAPSHOT/a-1-20261226.1015000-3.jar", "g/a/1-SNAPSHOT/a-1-20261226.101500.jar",
            "g/a/1-SNAPSHOT/a-1-20261226.101500-.jar", "g/a/1-SNAPSHOT/a-1-20261226101500-3.jar",
            "g/a/1-SNAPSHOT/b-1-20261226.101500-3.jar", "g/a/1-SNAPSHOT/a-2-20261226.101500-3.jar",
            "g/a/1-SNAPSHOT/a-20261226.101500-3.jar", "g/a/1-SNAPSHOT/a-1-20261226.101500-3",
            "g/a/1-SNAPSHOT/a-1-20261226.101500-3.", "g/a/1-SNAPSHOT/a-1-20261226.101500-3-",
            "g/a/1-SNAPSHOT/a-1-20261226.101500-3_x",
            "g/maven/metadata.xml-SNAPSHOT/maven-metadata.xml-20261226.101500-3.jar" })
    void servesNothingElse(final String path) {
        assertFalse(MavenFile.of(path).isPresent());
        assertThrows(IllegalArgumentException.class, () -> new MavenFile(path));
    }
}
