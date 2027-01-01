package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import de.vptr.nucleus.app.fill.LogCapture;

class ConfigProducerTest {

    @TempDir
    private Path directory;

    @Test
    void logsWarningWithItsPlace() throws IOException {
        final var file = Files.writeString(this.directory.resolve("nucleus.yaml"), """
                repositories:
                  maven:
                    format: maven
                    publicUrl: https://maven.example.org/
                    access: [anonymous]
                    upstreams: [{url: https://upstream.example.net/}]
                    deniedPaths: [org.example]
                store: {directory: /var/lib/nucleus, quota: 200 GiB}
                """);

        try (var log = new LogCapture()) {
            new ConfigProducer().config(file.toString());

            assertEquals(List.of("WARN " + file + ":7: repositories.maven.deniedPaths[0]: covers nothing unless the "
                    + "first directory has a dot in its name: write each part of the group as a directory, such as "
                    + "org/example/lib/1.4.2, and nothing of a URL before it"), log.entries());
        }
    }
}
