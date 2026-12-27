package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.TestProfile;

/** The packaged application serves the UI through its one endpoint, and nothing as a static resource. */
@QuarkusIntegrationTest
@TestProfile(LoopbackHostIT.Loopback.class)
class UiIT extends LinkRequests {

    private static final String UI_HOST = "Host: ui.example.org";

    @Test
    void sendsStatusPageWithProof() throws IOException {
        final var response = this.getTarget("/", UI_HOST, "Nucleus-UI-Proof: nucleus_ui_" + "ab".repeat(32));
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.toLowerCase(Locale.ROOT).contains("\r\ncontent-security-policy: default-src "), response);
        assertTrue(response.contains("<h1>nucleus</h1>"), response);
    }

    @Test
    void sendsCachePageWithProof() throws IOException {
        final var response = this.getTarget("/cache", UI_HOST, "Nucleus-UI-Proof: nucleus_ui_" + "ab".repeat(32));
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.contains("<title>nucleus: cache</title>"), response);
    }

    @Test
    void refusesWithoutProofAndUnknownHost() throws IOException {
        final var refused = this.getTarget("/", UI_HOST);
        assertTrue(refused.startsWith("HTTP/1.1 403 "), refused);
        final var unknown = this.getTarget("/", "Host: " + FORGED_NAME);
        assertTrue(unknown.startsWith("HTTP/1.1 421 "), unknown);
    }

    /** A static resource would skip the checks of {@code Host} and of the path (ADR-37). */
    @Test
    void packagesNoStaticResource() throws IOException {
        final List<Path> jars;
        try (var files = Files.walk(Path.of("target/quarkus-app"))) {
            jars = files.filter(file -> file.toString().endsWith(".jar")).toList();
        }
        assertFalse(jars.isEmpty());
        for (final var jar : jars) {
            assertEquals(List.of(), staticResources(jar), jar.toString());
        }
    }

    /** The check above can fail. */
    @Test
    void findsStaticResource(@TempDir final Path directory) throws IOException {
        final var jar = directory.resolve("with-resource.jar");
        try (var written = new JarOutputStream(Files.newOutputStream(jar))) {
            for (final var name : List.of("META-INF/resources/", "META-INF/resources/index.html", "ui/ui.css")) {
                written.putNextEntry(new JarEntry(name));
                written.closeEntry();
            }
        }
        assertEquals(List.of("META-INF/resources/index.html"), staticResources(jar));
    }

    /** The files of a jar that Quarkus would serve without asking the endpoint. */
    private static List<String> staticResources(final Path jar) throws IOException {
        try (var opened = new JarFile(jar.toFile())) {
            return opened.stream().map(JarEntry::getName)
                    .filter(name -> name.startsWith("META-INF/resources/") && !name.endsWith("/")).toList();
        }
    }
}
