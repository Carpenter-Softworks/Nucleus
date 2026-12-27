package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;

/** The packaged application, bound to loopback, takes the Host of a publicUrl and refuses another. */
@QuarkusIntegrationTest
@TestProfile(LoopbackHostIT.Loopback.class)
class LoopbackHostIT extends LinkRequests {

    @Test
    void acceptsConfiguredHost() throws IOException {
        // Not a package's name, so that no upstream is asked.
        final var response = this.getTarget("/-/ping", ACCEPTED_HOST);
        assertTrue(response.startsWith("HTTP/1.1 404 "), response);
    }

    @Test
    void refusesUnknownHost() throws IOException {
        final var response = this.get("Host: " + FORGED_NAME);
        assertTrue(response.startsWith("HTTP/1.1 421 "), response);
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
