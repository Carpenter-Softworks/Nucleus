package de.vptr.nucleus.e2e;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A release that no other test has: a POM, and a jar with random content above the 64 KiB up to which nucleus verifies
 * before it answers.
 */
final class Library {

    private static final String VERSION = "1.0";

    private final String artifactId = unique("a");
    private final byte[] pom;
    private final byte[] jar = zip(Map.of("content", random()));

    Library(final Library... dependencies) {
        this.pom = """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>probe</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                  <dependencies>%s</dependencies>
                </project>
                """
                .formatted(this.artifactId, VERSION, Stream.of(dependencies)
                        .map(dependency -> dependency.element("dependency")).collect(Collectors.joining()))
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Returns this library's coordinates in an element of this name. */
    String element(final String name) {
        return "<%1$s><groupId>probe</groupId><artifactId>%2$s</artifactId><version>%3$s</version></%1$s>"
                .formatted(name, this.artifactId, VERSION);
    }

    String pomPath() {
        return this.path(".pom");
    }

    String jarPath() {
        return this.path(".jar");
    }

    /** Returns the files of the release, checksums included, by their paths in a repository. */
    Map<String, byte[]> files() {
        return withChecksums(Map.of(this.pomPath(), this.pom, this.jarPath(), this.jar));
    }

    /** Returns these files of a repository and the SHA-1 file of each. */
    static Map<String, byte[]> withChecksums(final Map<String, byte[]> files) {
        return files.entrySet().stream()
                .flatMap(file -> Stream.of(file,
                        Map.entry(file.getKey() + ".sha1",
                                checksum("SHA-1", file.getValue()).getBytes(StandardCharsets.US_ASCII))))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** Returns the SHA-256 of the jar, in hex. */
    String jarSha256() {
        return checksum("SHA-256", this.jar);
    }

    private String path(final String extension) {
        return "probe/" + this.artifactId + "/" + VERSION + "/" + this.artifactId + "-" + VERSION + extension;
    }

    /** Returns a name with this prefix that nothing else has. */
    static String unique(final String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    /** Returns random content above the 64 KiB up to which nucleus verifies before it answers. */
    static byte[] random() {
        final var content = new byte[128 * 1024];
        new Random().nextBytes(content);
        return content;
    }

    /** Returns a ZIP of these entries. */
    static byte[] zip(final Map<String, byte[]> entries) {
        final var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (final var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    /** Returns the digest of the content by this algorithm, in hex. */
    static String checksum(final String algorithm, final byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(content));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
