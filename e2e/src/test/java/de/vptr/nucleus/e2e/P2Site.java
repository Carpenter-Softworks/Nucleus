package de.vptr.nucleus.e2e;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A p2 repository that no other test has, in a directory of its own, since the tests share an upstream and count its
 * requests by path. It holds one bundle with random content above the 64 KiB up to which nucleus verifies before it
 * answers, and the {@code content} and {@code artifacts} documents, each as a JAR or each as plain XML. The documents
 * can name Maven coordinates of the bundle, under which {@link #mavenFiles} has it.
 */
final class P2Site {

    private static final String VERSION = "1.2.0.v1";

    /** What the id of every generated bundle starts with. */
    static final String ID_PREFIX = "org.example.";

    private static final int CONTENT = 128 * 1024;

    /** Where the types of repositories are, which the documents name. */
    private static final String TYPES = "org.eclipse.equinox.internal.p2";

    /** The endings are p2's names for its readers: the one of {@code .xml} looks for a JAR first. */
    private static final String INDEX = """
            version=1
            metadata.repository.factory.order=content.xml.xz,content.xml,!
            artifact.repository.factory.order=artifacts.xml.xz,artifacts.xml,!
            """;

    private final String directory = newDirectory();
    private final String id;
    private final byte[] bundle;
    private final boolean packed;
    private final boolean named;

    private P2Site(final boolean packed, final boolean readable) {
        this(newId(), packed, readable, false);
    }

    private P2Site(final String id, final boolean packed, final boolean readable, final boolean named) {
        this.id = id;
        this.packed = packed;
        this.named = named;
        this.bundle = readable ? this.bundle() : random();
    }

    /** A repository whose documents are JARs, with an index that names XZ first, as public repositories have it. */
    static P2Site packed() {
        return new P2Site(true, true);
    }

    /** A repository whose documents are plain XML only. */
    static P2Site plain() {
        return new P2Site(false, true);
    }

    /**
     * A repository whose documents are JARs and whose bundle is no archive. p2 looks for a signature in every archive,
     * and one that ends early fails there, whatever p2 makes of the transfer. It takes this one as it is.
     */
    static P2Site unreadable() {
        return new P2Site(true, false);
    }

    /**
     * A repository whose documents are JARs, whose bundle has this id and whose documents name Maven coordinates of it.
     * The group is the directory, so that no other site has the same coordinates.
     */
    static P2Site withCoordinates(final String id) {
        return new P2Site(id, true, true, true);
    }

    /** Returns a name for a directory that no other has. */
    static String newDirectory() {
        return "r" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * Returns the files of a composite repository in this directory, by their paths in the upstream, with these
     * absolute locations of its children.
     */
    static Map<String, byte[]> composite(final String directory, final List<String> children) {
        final var files = new LinkedHashMap<String, byte[]>();
        files.put(directory + "/compositeContent.jar", jar("compositeContent.xml",
                compositeDocument("Metadata", "metadata.repository.CompositeMetadataRepository", children)));
        files.put(directory + "/compositeArtifacts.jar", jar("compositeArtifacts.xml",
                compositeDocument("Artifact", "artifact.repository.CompositeArtifactRepository", children)));
        return files;
    }

    private static String newId() {
        return ID_PREFIX + "b" + UUID.randomUUID().toString().replace("-", "");
    }

    /** Puts the files of the repository into the upstream. */
    P2Site published(final Upstream upstream) {
        this.files().forEach(upstream::publish);
        return this;
    }

    String directory() {
        return this.directory;
    }

    String id() {
        return this.id;
    }

    String version() {
        return VERSION;
    }

    /** Returns the line with which the director lists the bundle. */
    String unit() {
        return this.id + "=" + VERSION;
    }

    /** Returns the name of the bundle's file, which an installation has below {@code plugins} too. */
    String fileName() {
        return this.id + "_" + VERSION + ".jar";
    }

    /** Returns the path of the bundle below the repository's root, as it is asked for. */
    String bundlePath() {
        return this.directory + "/plugins/" + this.fileName();
    }

    /** Returns the path under which nucleus caches the bundle. */
    String cachedPath() {
        return "plugins/" + this.id + "/" + VERSION + "/-/" + this.directory;
    }

    /** Returns the SHA-256 of the bundle, in hex. */
    String sha256() {
        return Library.checksum("SHA-256", this.bundle);
    }

    /** Returns the files of the repository by their paths in the upstream. */
    Map<String, byte[]> files() {
        final var files = new LinkedHashMap<String, byte[]>();
        files.put(this.bundlePath(), this.bundle);
        this.put(files, "content", this.content());
        this.put(files, "artifacts", this.artifacts());
        if (this.packed) {
            files.put(this.directory + "/p2.index", INDEX.getBytes(StandardCharsets.UTF_8));
        }
        return files;
    }

    /** Returns the path of the bundle below the root of the Maven repository that {@link #mavenFiles} returns. */
    String mavenPath() {
        return this.mavenFile(".jar");
    }

    /**
     * Returns the files of a Maven repository that has the bundle under the coordinates that the documents name, by
     * their paths in it: the bundle, a POM and the metadata that lists the version, with their checksums.
     */
    Map<String, byte[]> mavenFiles() {
        final var pom = """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                </project>
                """.formatted(this.directory, this.id, VERSION);
        final var metadata = """
                <metadata>
                  <groupId>%1$s</groupId>
                  <artifactId>%2$s</artifactId>
                  <versioning>
                    <release>%3$s</release>
                    <versions><version>%3$s</version></versions>
                  </versioning>
                </metadata>
                """.formatted(this.directory, this.id, VERSION);
        return Library.withChecksums(Map.of(this.mavenPath(), this.bundle, this.mavenFile(".pom"),
                pom.getBytes(StandardCharsets.UTF_8), this.directory + "/" + this.id + "/maven-metadata.xml",
                metadata.getBytes(StandardCharsets.UTF_8)));
    }

    private String mavenFile(final String extension) {
        return this.directory + "/" + this.id + "/" + VERSION + "/" + this.id + "-" + VERSION + extension;
    }

    /** The properties by which Tycho finds the bundle in a Maven repository, or nothing. */
    private String coordinates() {
        return this.named ? """
                <property name='maven-groupId' value='%s'/>
                <property name='maven-artifactId' value='%s'/>
                <property name='maven-version' value='%s'/>
                <property name='maven-repository' value='central'/>
                """.formatted(this.directory, this.id, VERSION) : "";
    }

    private void put(final Map<String, byte[]> files, final String name, final String document) {
        final var path = this.directory + "/" + name;
        if (this.packed) {
            files.put(path + ".jar", jar(name + ".xml", document));
        } else {
            files.put(path + ".xml", document.getBytes(StandardCharsets.UTF_8));
        }
    }

    private String content() {
        return """
                <?xml version='1.0' encoding='UTF-8'?>
                <?metadataRepository version='1.1.0'?>
                <repository name='%1$s' version='1'
                    type='%4$s.metadata.repository.LocalMetadataRepository'>
                  <units size='1'>
                    <unit id='%2$s' version='%3$s'>
                      <update id='%2$s' range='[0.0.0,%3$s)' severity='0'/>
                      %5$s
                      <provides size='3'>
                        <provided namespace='org.eclipse.equinox.p2.iu' name='%2$s' version='%3$s'/>
                        <provided namespace='osgi.bundle' name='%2$s' version='%3$s'/>
                        <provided namespace='org.eclipse.equinox.p2.eclipse.type' name='bundle' version='1.0.0'/>
                      </provides>
                      <artifacts size='1'><artifact classifier='osgi.bundle' id='%2$s' version='%3$s'/></artifacts>
                      <touchpoint id='org.eclipse.equinox.p2.osgi' version='1.0.0'/>
                      <touchpointData size='1'>
                        <instructions size='1'>
                          <instruction key='manifest'>Bundle-SymbolicName: %2$s&#xA;Bundle-Version: %3$s</instruction>
                        </instructions>
                      </touchpointData>
                    </unit>
                  </units>
                </repository>
                """.formatted(this.directory, this.id, VERSION, TYPES,
                this.named ? "<properties size='4'>" + this.coordinates() + "</properties>" : "");
    }

    private String artifacts() {
        return """
                <?xml version='1.0' encoding='UTF-8'?>
                <?artifactRepository version='1.1.0'?>
                <repository name='%1$s' type='org.eclipse.equinox.p2.artifact.repository.simpleRepository' version='1'>
                  <mappings size='1'>
                    <rule filter='(&amp; (classifier=osgi.bundle))' output='${repoUrl}/plugins/${id}_${version}.jar'/>
                  </mappings>
                  <artifacts size='1'>
                    <artifact classifier='osgi.bundle' id='%2$s' version='%3$s'>
                      <properties size='%6$d'>
                        %7$s
                        <property name='artifact.size' value='%4$d'/>
                        <property name='download.size' value='%4$d'/>
                        <property name='download.checksum.sha-256' value='%5$s'/>
                      </properties>
                    </artifact>
                  </artifacts>
                </repository>
                """.formatted(this.directory, this.id, VERSION, this.bundle.length, this.sha256(), this.named ? 7 : 3,
                this.coordinates());
    }

    private static String compositeDocument(final String kind, final String type, final List<String> children) {
        return """
                <?xml version='1.0' encoding='UTF-8'?>
                <?composite%sRepository version='1.0.0'?>
                <repository name='composite' type='%s.%s' version='1.0.0'>
                  <properties size='1'><property name='p2.timestamp' value='%d'/></properties>
                  <children size='%d'>%s</children>
                </repository>
                """.formatted(kind, TYPES, type, System.currentTimeMillis(), children.size(),
                children.stream().map("<child location='%s'/>"::formatted).collect(Collectors.joining()));
    }

    /** A bundle of OSGi with its manifest and a member of random content, which does not compress. */
    private byte[] bundle() {
        final var manifest = """
                Manifest-Version: 1.0
                Bundle-ManifestVersion: 2
                Bundle-SymbolicName: %s
                Bundle-Version: %s

                """.formatted(this.id, VERSION);
        return zip(Map.of("META-INF/MANIFEST.MF", manifest.getBytes(StandardCharsets.UTF_8), "random.bin", random()));
    }

    private static byte[] random() {
        final var content = new byte[CONTENT];
        new Random().nextBytes(content);
        return content;
    }

    private static byte[] jar(final String entry, final String document) {
        return zip(Map.of(entry, document.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] zip(final Map<String, byte[]> entries) {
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
}
