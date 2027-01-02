package de.vptr.nucleus.e2e;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A version of a Python project that no other test has, as an index holds it: its JSON page, its wheel, which has a
 * member of random content above the 64 KiB up to which nucleus verifies before it answers, and the wheel's metadata
 * file. The page links the wheel below the upstream's segment of one {@link Behaviour}, so that only the repository
 * with that upstream should serve it. The upstream has its files where a repository has them, below the project's name,
 * or in directories of their own below {@link #ARTIFACT_BASE_URL}.
 */
final class PypiPackage {

    /** The directory of the upstream below which some projects have their files. */
    private static final String PACKAGES = "packages/";

    /** The place of these files at the upstream that answers well: the {@code artifact-base-url} of its index. */
    static final String ARTIFACT_BASE_URL =
            "https://upstream:" + UpstreamServer.PORT + "/" + Behaviour.PLAIN.segment() + "/" + PACKAGES;

    private static final String VERSION = "1.0.0";

    /** The member with the random content. */
    private static final String MEMBER = "content.bin";

    private static final int CONTENT = 128 * 1024;

    /** Its own normalised name, which is also that of its module. */
    private final String name = "p" + UUID.randomUUID().toString().replace("-", "");
    private final Behaviour behaviour;
    private final byte[] content = random(CONTENT);
    private final byte[] metadata;
    private final byte[] wheel;
    /** Where the upstream has the wheel and its metadata file. */
    private final String directory;

    private PypiPackage(final Behaviour behaviour, final Optional<PypiPackage> dependency, final String description,
            final boolean inPackages) {
        this.behaviour = behaviour;
        this.directory = inPackages ? PACKAGES + "ab/cd/" : this.pagePath();
        this.metadata = """
                Metadata-Version: 2.1
                Name: %s
                Version: %s
                %s
                %s
                """
                .formatted(this.name, VERSION,
                        dependency.map(one -> "Requires-Dist: " + one.requirement() + "\n").orElse(""), description)
                .getBytes(StandardCharsets.US_ASCII);
        this.wheel = this.pack();
    }

    static PypiPackage of(final Behaviour behaviour) {
        return new PypiPackage(behaviour, Optional.empty(), "", false);
    }

    static PypiPackage depending(final Behaviour behaviour, final PypiPackage dependency) {
        return new PypiPackage(behaviour, Optional.of(dependency), "", false);
    }

    /**
     * A project of the upstream that answers well with its files below {@link #ARTIFACT_BASE_URL}, which may depend on
     * another.
     */
    static PypiPackage inPackages(final Optional<PypiPackage> dependency) {
        return new PypiPackage(Behaviour.PLAIN, dependency, "", true);
    }

    /** A project whose metadata file is above 64 KiB too, so that nucleus begins to answer for it as well. */
    static PypiPackage withLargeMetadata(final Behaviour behaviour) {
        return new PypiPackage(behaviour, Optional.empty(),
                Base64.getMimeEncoder(76, new byte[] { '\n' }).encodeToString(random(CONTENT)), false);
    }

    /** Returns what a project that depends on this version names. */
    String requirement() {
        return this.name + "==" + VERSION;
    }

    /** Returns the path of the project's page in a repository. */
    String pagePath() {
        return this.name + "/";
    }

    /** Returns the path of the wheel in a repository, under which nucleus caches it too. */
    String wheelPath() {
        return this.pagePath() + this.filename();
    }

    /** Returns the path of the wheel at the upstream. */
    String upstreamWheelPath() {
        return this.directory + this.filename();
    }

    /** Returns the path of the wheel below {@link #ARTIFACT_BASE_URL}, if the upstream has it there. */
    String artifactPath() {
        return this.upstreamWheelPath().substring(PACKAGES.length());
    }

    /** Returns the path of the metadata file in a repository. */
    String metadataPath() {
        return this.wheelPath() + ".metadata";
    }

    /** Returns the path under which nucleus caches the metadata file. */
    String cachedMetadataPath() {
        return this.wheelPath() + "/metadata";
    }

    /** Returns where the member with the random content is below the directory that the project is installed in. */
    String installedMember() {
        return this.name + "/" + MEMBER;
    }

    /** Returns the SHA-256 of the member with the random content, in hex. */
    String memberSha256() {
        return Library.checksum("SHA-256", this.content);
    }

    /** Returns the SHA-256 of the wheel, in hex. */
    String wheelSha256() {
        return Library.checksum("SHA-256", this.wheel);
    }

    /** Returns the files of the upstream by their paths: the page of the project, the wheel and its metadata file. */
    Map<String, byte[]> files() {
        return this.filesNaming(this.wheelSha256(), this.metadataSha256());
    }

    /** Returns the same files, but the page names a wrong digest for the metadata file, or else for the wheel. */
    Map<String, byte[]> filesWithWrongDigest(final boolean ofMetadata) {
        final var wrong = this.memberSha256();
        return ofMetadata ? this.filesNaming(this.wheelSha256(), wrong)
                : this.filesNaming(wrong, this.metadataSha256());
    }

    private Map<String, byte[]> filesNaming(final String wheelDigest, final String metadataDigest) {
        final var page = """
                {"meta":{"api-version":"1.0"},"name":"%s","files":[{"filename":"%s",\
                "url":"https://upstream:%d/%s/%s","hashes":{"sha256":"%s"},"core-metadata":{"sha256":"%s"}}]}"""
                .formatted(this.name, this.filename(), UpstreamServer.PORT, this.behaviour.segment(),
                        this.upstreamWheelPath(), wheelDigest, metadataDigest);
        return Map.of(this.pagePath() + UpstreamServer.INDEX, page.getBytes(StandardCharsets.US_ASCII),
                this.upstreamWheelPath(), this.wheel, this.upstreamWheelPath() + ".metadata", this.metadata);
    }

    private String metadataSha256() {
        return Library.checksum("SHA-256", this.metadata);
    }

    private String filename() {
        return this.name + "-" + VERSION + "-py3-none-any.whl";
    }

    private static byte[] random(final int length) {
        final var bytes = new byte[length];
        new Random().nextBytes(bytes);
        return bytes;
    }

    /** A pure wheel: a module with the member, and its {@code .dist-info}, whose record names every other file. */
    private byte[] pack() {
        final var info = this.name + "-" + VERSION + ".dist-info/";
        final var members = new LinkedHashMap<String, byte[]>();
        members.put(this.name + "/__init__.py", new byte[0]);
        members.put(this.installedMember(), this.content);
        members.put(info + "METADATA", this.metadata);
        members.put(info + "WHEEL", """
                Wheel-Version: 1.0
                Generator: nucleus
                Root-Is-Purelib: true
                Tag: py3-none-any
                """.getBytes(StandardCharsets.US_ASCII));
        final var record = new StringBuilder();
        members.forEach((path, bytes) -> record
                .append("%s,sha256=%s,%d%n".formatted(path, Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(HexFormat.of().parseHex(Library.checksum("SHA-256", bytes))), bytes.length)));
        record.append(info).append("RECORD,,\n");
        members.put(info + "RECORD", record.toString().getBytes(StandardCharsets.US_ASCII));
        final var packed = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(packed)) {
            for (final var member : members.entrySet()) {
                zip.putNextEntry(new ZipEntry(member.getKey()));
                zip.write(member.getValue());
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return packed.toByteArray();
    }
}
