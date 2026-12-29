package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * The list of images, that each reference the repository repeats is the same everywhere, and that the downloads of the
 * JDK and of the starter kit fit theirs.
 */
class ImagesTest {

    private static final Pattern PINNED = Pattern.compile("[^:@]+:[\\w.-]+@sha256:[0-9a-f]{64}");

    /** The images that {@code make e2e-images} builds, each from the Dockerfile in the directory of its service. */
    private static final Map<String, String> BUILT = Map.of("p2-director", "jre", "tycho", "maven-3.9");

    @Test
    void listsImagesPinnedByTagAndDigest() {
        final var images = Images.all();

        assertEquals(Set.of("ryuk", "postgres", "jre", "maven-3.9", "maven-3", "maven-4", "dependency-check", "npm",
                "pnpm", "uv", "p2-director", "tycho", "docker", "podman", "crane", "apt"), images.keySet());
        images.forEach((service, reference) -> assertEquals(!BUILT.containsKey(service),
                PINNED.matcher(reference).matches(), service));
    }

    @Test
    void buildsImagesFromListedOnes() throws IOException {
        for (final var built : BUILT.entrySet()) {
            assertTrue(Images.of(built.getKey()).startsWith("localhost/nucleus-e2e/"), built.getKey());
            assertEquals(List.of(Images.of(built.getValue())), values(built.getKey() + "/Dockerfile", "FROM "));
        }
    }

    @Test
    void repeatsRyuk() throws IOException {
        final var expected = List.of(Images.of("ryuk"));

        assertEquals(expected, values("src/test/resources/testcontainers.properties", "ryuk.container.image="));
        assertEquals(expected, values("../app/src/test/resources/testcontainers.properties", "ryuk.container.image="));
    }

    @Test
    void repeatsPostgres() throws IOException {
        final var expected = List.of(Images.of("postgres"));

        assertEquals(expected, values("../app/src/main/resources/application.properties",
                "quarkus.datasource.devservices.image-name="));
        assertEquals(List.of(Images.of("postgres").substring("postgres:".length())),
                values("../deploy/compose.yaml", "image: postgres:"));
    }

    @Test
    void repeatsTheJre() throws IOException {
        final var jre = Images.of("jre");

        assertEquals(List.of("--platform=$BUILDPLATFORM " + jre + " AS store", jre),
                values("../deploy/Dockerfile", "FROM "));
    }

    /** The release builds the image for arm64 on x86-64, without an emulator. */
    @Test
    void runsNothingInTheLastStage() throws IOException {
        final var dockerfile = Files.readString(Path.of("../deploy/Dockerfile"));
        final var lastStage = dockerfile.substring(dockerfile.lastIndexOf("\nFROM "));

        assertFalse(Pattern.compile("(?im)^\\s*RUN\\s").matcher(lastStage).find());
    }

    /** Renovate moves only the image: this fails until the download of the JDK was moved by hand. */
    @Test
    void downloadsTheJdkOfTheJre() throws IOException {
        final var build = tag("jre").replace("-jre", "");
        final var file =
                "jdk-" + build.replace("_", "%2B") + "/OpenJDK25U-jdk_${arch}_linux_hotspot_" + build + ".tar.gz";

        assertEquals(List.of(file), values("../.github/download_jdk.sh",
                "https://github.com/adoptium/temurin25-binaries/releases/download/"));
    }

    /** Renovate moves only the tag: this fails until the download of the kit was moved by hand. */
    @Test
    void downloadsTheKitOfTheDirectorsTag() throws IOException {
        final var version = Pattern.quote(tag("p2-director"));
        final var kit = "[0-9a-f]{64} https://archive\\.eclipse\\.org/equinox/drops/R-" + version
                + "-\\d{12}/EclipseRT-OSGi-StarterKit-" + version + "-linux-gtk-x86_64\\.tar\\.gz /tmp/kit\\.tar\\.gz";

        final var downloads = values("p2-director/Dockerfile", "ADD --checksum=sha256:");

        assertEquals(1, downloads.size());
        assertTrue(downloads.getFirst().matches(kit), downloads::getFirst);
    }

    /** Returns the tag of a service's image. */
    private static String tag(final String service) {
        return Images.of(service).replaceFirst("@.*", "").replaceFirst(".*:", "");
    }

    /** Returns what follows the prefix on each line of the file that starts with it, indentation aside. */
    private static List<String> values(final String file, final String prefix) throws IOException {
        return Files.readAllLines(Path.of(file)).stream().map(String::strip).filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length())).toList();
    }
}
