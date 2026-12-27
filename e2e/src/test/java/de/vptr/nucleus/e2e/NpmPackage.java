package de.vptr.nucleus.e2e;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/**
 * A version of an npm package that no other test has, as a registry holds it: its documents and its tarball, which has
 * a member of random content above the 64 KiB up to which nucleus verifies before it answers. The documents link the
 * tarball below the upstream's segment of one {@link Behaviour}, so that only the repository with that upstream should
 * serve it.
 */
final class NpmPackage {

    static final String VERSION = "1.0.0";

    /** The member with the random content. */
    private static final String MEMBER = "content.bin";

    private static final int CONTENT = 128 * 1024;

    private static final int BLOCK = 512;

    private final String name;
    private final Behaviour behaviour;
    private final byte[] content = new byte[CONTENT];
    private final byte[] tarball;

    private NpmPackage(final String name, final Behaviour behaviour) {
        this.name = name;
        this.behaviour = behaviour;
        new Random().nextBytes(this.content);
        this.tarball = this.pack();
    }

    static NpmPackage unscoped(final Behaviour behaviour) {
        return new NpmPackage(unique("p"), behaviour);
    }

    static NpmPackage scoped(final Behaviour behaviour) {
        return new NpmPackage("@" + unique("s") + "/" + unique("p"), behaviour);
    }

    String name() {
        return this.name;
    }

    /** Returns the path under which nucleus caches the tarball. */
    String cachedPath() {
        return this.name + "/" + VERSION;
    }

    /** Returns the path of the tarball in a repository. */
    String tarballPath() {
        return this.name + "/-/" + this.name.substring(this.name.indexOf('/') + 1) + "-" + VERSION + ".tgz";
    }

    /** Returns where the member with the random content is in a project that has the package installed. */
    String installedMember() {
        return "node_modules/" + this.name + "/" + MEMBER;
    }

    /** Returns the SHA-256 of the member with the random content, in hex. */
    String memberSha256() {
        return Library.checksum("SHA-256", this.content);
    }

    /** Returns the {@code integrity} of the tarball, as the documents name it. */
    String integrity() {
        return "sha512-" + Base64.getEncoder()
                .encodeToString(HexFormat.of().parseHex(Library.checksum("SHA-512", this.tarball)));
    }

    /**
     * Returns the files of the upstream by their paths: the document of the package, that of the version, and the
     * tarball.
     */
    Map<String, byte[]> files() {
        final var version = """
                {"name":"%s","version":"%s","dist":{"tarball":"https://upstream:%d/%s/%s",\
                "integrity":"%s","shasum":"%s"}}""".formatted(this.name, VERSION, UpstreamServer.PORT,
                this.behaviour.segment(), this.tarballPath(), this.integrity(),
                Library.checksum("SHA-1", this.tarball));
        final var document = """
                {"name":"%1$s","dist-tags":{"latest":"%2$s"},"versions":{"%2$s":%3$s}}""".formatted(this.name, VERSION,
                version);
        return Map.of(this.name + "/" + UpstreamServer.INDEX, document.getBytes(StandardCharsets.US_ASCII),
                this.name + "/" + VERSION + "/" + UpstreamServer.INDEX, version.getBytes(StandardCharsets.US_ASCII),
                this.tarballPath(), this.tarball);
    }

    private static String unique(final String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    /** A gzipped tar, in the ustar format, of the manifest and the member below {@code package/}. */
    private byte[] pack() {
        final var manifest = """
                {"name":"%s","version":"%s"}""".formatted(this.name, VERSION).getBytes(StandardCharsets.US_ASCII);
        final var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            entry(gzip, "package/package.json", manifest);
            entry(gzip, "package/" + MEMBER, this.content);
            // Two empty blocks end the archive.
            gzip.write(new byte[2 * BLOCK]);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    /** A header block, then the content, padded to whole blocks. */
    private static void entry(final GZIPOutputStream out, final String path, final byte[] content) throws IOException {
        final var header = new byte[BLOCK];
        field(header, 0, path);
        field(header, 100, "0000644");
        field(header, 108, "0000000");
        field(header, 116, "0000000");
        field(header, 124, "%011o".formatted(content.length));
        field(header, 136, "%011o".formatted(0));
        // The checksum is made with its own field full of spaces.
        Arrays.fill(header, 148, 156, (byte) ' ');
        field(header, 156, "0");
        field(header, 257, "ustar");
        field(header, 263, "00");
        var sum = 0;
        for (final var one : header) {
            sum += Byte.toUnsignedInt(one);
        }
        field(header, 148, "%06o\0".formatted(sum));
        out.write(header);
        out.write(content);
        out.write(new byte[(BLOCK - content.length % BLOCK) % BLOCK]);
    }

    private static void field(final byte[] header, final int offset, final String value) {
        final var bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, header, offset, bytes.length);
    }
}
