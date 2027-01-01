package de.vptr.nucleus.e2e;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * An image that no other test has, as a registry holds it: an index of the manifests for two platforms, each with a
 * configuration of its own and the same layer, or a single manifest without an index. The layer has one member of
 * random content above the 64 KiB up to which nucleus verifies before it answers. It is the only one, since a client
 * that fails to unpack a first layer may give up the download of a second.
 */
final class OciImage {

    /** The media types that an image is made of. */
    enum Types {

        OCI("application/vnd.oci.image.index.v1+json", "application/vnd.oci.image.manifest.v1+json",
                "application/vnd.oci.image.config.v1+json", "application/vnd.oci.image.layer.v1.tar+gzip"),
        /** Docker's own, which many public images still have. */
        DOCKER("application/vnd.docker.distribution.manifest.list.v2+json",
                "application/vnd.docker.distribution.manifest.v2+json",
                "application/vnd.docker.container.image.v1+json", "application/vnd.docker.image.rootfs.diff.tar.gzip");

        final String index;
        final String manifest;
        final String config;
        final String layer;

        Types(final String index, final String manifest, final String config, final String layer) {
            this.index = index;
            this.manifest = manifest;
            this.config = config;
            this.layer = layer;
        }
    }

    static final String TAG = "1.0";

    /** The member of the layer. */
    static final String MEMBER = "content.bin";

    private static final int CONTENT = 128 * 1024;

    /** The platform of the tests' machine: a client may refuse a single manifest for another one. */
    private static final String ARCHITECTURE = "aarch64".equals(System.getProperty("os.arch")) ? "arm64" : "amd64";

    private final Types types;
    private final boolean embeds;
    private final String name;
    private final String memberSha256;
    private final String layerDigest;
    private final String taggedDigest;
    private final Map<String, byte[]> files = new LinkedHashMap<>();

    private OciImage(final String name, final int size, final Types types, final boolean single, final boolean embeds) {
        this.types = types;
        this.embeds = embeds;
        this.name = name;
        final var content = new byte[size];
        new Random().nextBytes(content);
        this.memberSha256 = Library.checksum("SHA-256", content);
        final var tar = Tar.of(Map.of(MEMBER, content));
        final var layer = Tar.gzip(tar);
        this.layerDigest = digest(layer);
        this.files.put(this.layerPath(), layer);
        final var tagged = single ? this.manifest(ARCHITECTURE, digest(tar), layer)
                : """
                        {"schemaVersion":2,"mediaType":"%s","manifests":[%s,%s]}""".formatted(types.index,
                        this.platform("amd64", digest(tar), layer), this.platform("arm64", digest(tar), layer))
                        .getBytes(StandardCharsets.US_ASCII);
        this.taggedDigest = digest(tagged);
        this.files.put(this.path("manifests", TAG), tagged);
        this.files.put(this.path("manifests", this.taggedDigest), tagged);
    }

    /** An image whose name is one segment. */
    static OciImage of() {
        return of(CONTENT);
    }

    /** As {@link #of()}, with a member of this many bytes. */
    static OciImage of(final int size) {
        return new OciImage(Library.unique("i"), size, Types.OCI, false, false);
    }

    /** An image whose name is this segment, as {@code library}, and one of its own. */
    static OciImage below(final String segment) {
        return new OciImage(segment + "/" + Library.unique("i"), CONTENT, Types.OCI, false, false);
    }

    /** As {@link #of()}, with Docker's own media types: a manifest list and what it names. */
    static OciImage ofDocker() {
        return new OciImage(Library.unique("i"), CONTENT, Types.DOCKER, false, false);
    }

    /** As {@link #ofDocker()}, with the manifest for the platform of this machine alone. */
    static OciImage ofDockerSingle() {
        return new OciImage(Library.unique("i"), CONTENT, Types.DOCKER, true, false);
    }

    /** As {@link #of()}, with each manifest also holding its configuration, as Docker's {@code debian} has it. */
    static OciImage ofEmbedding() {
        return new OciImage(Library.unique("i"), CONTENT, Types.OCI, false, true);
    }

    String name() {
        return this.name;
    }

    /** Returns the SHA-256 of the member of the layer, in hex. */
    String memberSha256() {
        return this.memberSha256;
    }

    /** Returns the digest of the layer, with its algorithm. */
    String layerDigest() {
        return this.layerDigest;
    }

    /** Returns the path of the layer at the upstream. */
    String layerPath() {
        return this.path("blobs", this.layerDigest);
    }

    /** Returns the digest of what the tag names, the index or the single manifest, with its algorithm. */
    String taggedDigest() {
        return this.taggedDigest;
    }

    /** Returns the files of the upstream by their paths. */
    Map<String, byte[]> files() {
        return this.files;
    }

    /** Adds the configuration and the manifest of a platform, and returns the manifest's entry in the index. */
    private String platform(final String architecture, final String diffId, final byte[] layer) {
        final var manifest = this.manifest(architecture, diffId, layer);
        this.files.put(this.path("manifests", digest(manifest)), manifest);
        return """
                {%s,"platform":{"architecture":"%s","os":"linux"}}"""
                .formatted(descriptor(this.types.manifest, manifest), architecture);
    }

    /** Adds the configuration of a platform and returns its manifest. */
    private byte[] manifest(final String architecture, final String diffId, final byte[] layer) {
        final var config = """
                {"architecture":"%s","os":"linux","config":{},"rootfs":{"type":"layers","diff_ids":["%s"]}}"""
                .formatted(architecture, diffId).getBytes(StandardCharsets.US_ASCII);
        this.files.put(this.path("blobs", digest(config)), config);
        final var data = this.embeds ? ",\"data\":\"" + Base64.getEncoder().encodeToString(config) + "\"" : "";
        return """
                {"schemaVersion":2,"mediaType":"%s","config":{%s%s},"layers":[{%s}]}""".formatted(this.types.manifest,
                descriptor(this.types.config, config), data, descriptor(this.types.layer, layer))
                .getBytes(StandardCharsets.US_ASCII);
    }

    private String path(final String kind, final String reference) {
        return "v2/" + this.name + "/" + kind + "/" + reference;
    }

    /** Returns the members of a descriptor, without its braces. */
    static String descriptor(final String type, final byte[] content) {
        return """
                "mediaType":"%s","digest":"%s","size":%d""".formatted(type, digest(content), content.length);
    }

    static String digest(final byte[] content) {
        return "sha256:" + Library.checksum("SHA-256", content);
    }
}
