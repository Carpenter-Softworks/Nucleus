package de.vptr.nucleus.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.p2.P2File;

/** What {@link RepositoryUpstream} serves as a p2 repository, and how to read what nucleus makes of it. */
final class P2Documents {

    private P2Documents() {
    }

    /** The id of a plugin, a feature or a binary of its own. */
    static String bundle() {
        return "b" + UUID.randomUUID().toString().replace("-", "");
    }

    /** A JAR with this one entry, as p2 packs a document. */
    static byte[] jar(final String entry, final String document) {
        final var packed = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(packed)) {
            zip.putNextEntry(new ZipEntry(entry));
            zip.write(document.getBytes(StandardCharsets.UTF_8));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return packed.toByteArray();
    }

    /** The content of the first entry of a JAR that a response holds, one character for each byte. */
    static String unpacked(final String jar) throws IOException {
        try (var zip = new ZipInputStream(new ByteArrayInputStream(jar.getBytes(StandardCharsets.ISO_8859_1)))) {
            Objects.requireNonNull(zip.getNextEntry());
            return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * What an artifacts document says of a file such as {@code plugins/a_1.0.0.jar}: the SHA-256 of this content, or no
     * checksum where there is none.
     */
    static String listed(final String file, final byte... content) {
        final var artifact = (P2File.Artifact) P2File.of(file).orElseThrow();
        final var checksum = content.length == 0 ? ""
                : "<property name='download.checksum.sha-256' value='" + Digest.sha256Of(content).hex() + "'/>";
        return "<artifact classifier='%s' id='%s' version='%s'><properties>%s</properties></artifact>"
                .formatted(artifact.classifier(), artifact.id(), artifact.version(), checksum);
    }

    /** An artifacts document with these entries. */
    static String artifacts(final String... listed) {
        return "<?xml version='1.0' encoding='UTF-8'?><repository><artifacts>" + String.join("", listed)
                + "</artifacts></repository>";
    }
}
