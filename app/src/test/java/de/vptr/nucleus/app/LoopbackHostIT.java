package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;

/** The packaged application, bound to loopback, takes the Host of a publicUrl and no other. */
@QuarkusIntegrationTest
@TestProfile(LoopbackHostIT.Loopback.class)
class LoopbackHostIT {

    private static final int TIMEOUT_MILLIS = 10_000;

    @TestHTTPResource("/")
    URI root;

    @Test
    void acceptsConfiguredHost() throws IOException {
        final var response = this.get("npm.example.org");
        assertTrue(response.startsWith("HTTP/1.1 404 "), response);
    }

    @Test
    void refusesUnknownHost() throws IOException {
        final var response = this.get("evil.example.net");
        assertTrue(response.startsWith("HTTP/1.1 421 "), response);
    }

    /** Over a raw socket, since the JDK's client refuses to set {@code Host}. */
    private String get(final String host) throws IOException {
        try (var socket = new Socket()) {
            socket.setSoTimeout(TIMEOUT_MILLIS);
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), this.root.getPort()),
                    TIMEOUT_MILLIS);
            final var request = "GET / HTTP/1.1\r\nConnection: close\r\nHost: " + host + "\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    /**
     * The test's configuration file, which the packaged application does not find by itself, and the log file, from
     * which Quarkus's launcher learns the port. devkit's failsafe configuration switches the log off.
     */
    @SuppressWarnings("PMD.PublicMemberInNonPublicType") // Quarkus needs its public constructor
    public static class Loopback implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.http.host", InetAddress.getLoopbackAddress().getHostAddress(), "nucleus.config.file",
                    System.getProperty("user.dir") + "/target/test-classes/nucleus.yaml", "quarkus.log.file.enabled",
                    "true");
        }
    }
}
