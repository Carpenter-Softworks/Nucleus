package de.vptr.nucleus.e2e;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Images that no other test has and that hide a manifest: the first brings it in as its configuration, and then an
 * index names that as a manifest. Its layer has a URL at {@link Upstream#OUTSIDE}.
 */
final class HiddenManifest {

    private static final OciImage.Types TYPES = OciImage.Types.OCI;

    private final String name = Library.unique("h");
    private final Map<String, byte[]> files = new LinkedHashMap<>();
    private final List<String> references;
    private final String layerPath;
    private final String hiddenPath;

    /**
     * Makes the images.
     *
     * @param embedded
     *            whether the first image also holds its configuration in its manifest
     * @param twoPulls
     *            whether the index is an image of its own, to be pulled after the first, and not a part of one
     */
    HiddenManifest(final boolean embedded, final boolean twoPulls) {
        final var layer = Library.random();
        this.layerPath = this.path("blobs", layer);
        // As a blob it is so large, in small members, that nucleus has begun to send it when it reaches the URL.
        final var hidden = this.manifest("{}".getBytes(StandardCharsets.US_ASCII),
                embedded ? ""
                        : ",\"annotations\":{" + "\"a\":\"%s\",".formatted("x".repeat(1024)).repeat(3 * 1024)
                                + "\"z\":\"\"}",
                layer,
                ",\"urls\":[\"https://" + Upstream.OUTSIDE + ":" + UpstreamServer.PORT + "/" + this.layerPath + "\"]");
        this.hiddenPath = this.path("blobs", hidden);
        final var first = this.manifest(hidden,
                embedded ? ",\"data\":\"" + Base64.getEncoder().encodeToString(hidden) + "\"" : "", Library.random(),
                "");
        this.add("manifests", first);
        final var naming = this.index(OciImage.descriptor(TYPES.manifest, hidden));
        if (twoPulls) {
            this.references = List.of(OciImage.digest(first), OciImage.digest(naming));
        } else {
            // containerd fetches level by level, and has to hold the manifest before it reaches the index that names
            // it.
            final var between = this.index(OciImage.descriptor(TYPES.index, naming));
            this.references = List.of(OciImage.digest(
                    this.index(OciImage.descriptor(TYPES.manifest, first), OciImage.descriptor(TYPES.index, between))));
        }
    }

    String name() {
        return this.name;
    }

    /** Returns the digests of what is to be pulled, in this order. */
    List<String> references() {
        return this.references;
    }

    /** Returns the path of the layer of the hidden manifest, at {@link Upstream#OUTSIDE} too. */
    String layerPath() {
        return this.layerPath;
    }

    /** Returns the path of the hidden manifest as a blob. */
    String hiddenPath() {
        return this.hiddenPath;
    }

    /** Returns the files of the upstream by their paths. The hidden manifest is there as a blob alone. */
    Map<String, byte[]> files() {
        return this.files;
    }

    /** Returns a manifest, after adding what it names. The texts are further members of the two descriptors. */
    private byte[] manifest(final byte[] config, final String configMore, final byte[] layer, final String layerMore) {
        this.add("blobs", config);
        this.add("blobs", layer);
        return """
                {"schemaVersion":2,"mediaType":"%s","config":{%s%s},"layers":[{%s%s}]}"""
                .formatted(TYPES.manifest, OciImage.descriptor(TYPES.config, config), configMore,
                        OciImage.descriptor(TYPES.layer, layer), layerMore)
                .getBytes(StandardCharsets.US_ASCII);
    }

    /** Adds an index with these descriptors and returns it. */
    private byte[] index(final String... descriptors) {
        final var index = """
                {"schemaVersion":2,"mediaType":"%s","manifests":[{%s}]}"""
                .formatted(TYPES.index, String.join("},{", descriptors)).getBytes(StandardCharsets.US_ASCII);
        this.add("manifests", index);
        return index;
    }

    private void add(final String kind, final byte[] content) {
        this.files.put(this.path(kind, content), content);
    }

    private String path(final String kind, final byte[] content) {
        return "v2/" + this.name + "/" + kind + "/" + OciImage.digest(content);
    }
}
