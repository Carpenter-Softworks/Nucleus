package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;

/** At DEBUG, the HTTP library writes logins and signed URLs. */
@QuarkusTest
@TestProfile(HttpClientLogTest.ApacheAtDebug.class)
class HttpClientLogTest {

    @Test
    void clientLogStaysAtInfo() {
        assertTrue(Logger.getLogger("org.apache.other").isDebugEnabled(), "the profile took effect");
        assertFalse(Logger.getLogger("org.apache.hc.client5.http.headers").isDebugEnabled());
    }

    /** Someone turns DEBUG on above the library, which would take the library along. */
    @SuppressWarnings("PMD.PublicMemberInNonPublicType") // Quarkus needs its public constructor
    public static class ApacheAtDebug implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.log.category.\"org.apache\".level", "DEBUG");
        }
    }
}
