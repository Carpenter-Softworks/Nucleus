package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.main.QuarkusMainLauncher;
import io.quarkus.test.junit.main.QuarkusMainTest;

@QuarkusMainTest
@TestProfile(InvalidConfigStartupTest.UnknownKey.class)
class InvalidConfigStartupTest {

    private static final String FILE = "src/test/resources/unknown-key.yaml";

    /** On a thread of its own, since a start that wrongly succeeds runs on and ignores an interrupt. */
    @Test
    @Timeout(value = 20, threadMode = ThreadMode.SEPARATE_THREAD)
    void stopsWithTheProblem(final QuarkusMainLauncher launcher) {
        final var result = launcher.launch();
        assertEquals(1, result.exitCode());
        assertTrue(result.getOutput().contains(FILE + ":4: repositories.npm: unknown key"), result::getOutput);
    }

    /**
     * Names a file with a key that nucleus does not know. The test setup turns the console log off, but the problem is
     * reported there.
     */
    @SuppressWarnings("PMD.PublicMemberInNonPublicType") // Quarkus needs its public constructor
    public static class UnknownKey implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("nucleus.config.file", FILE, "quarkus.log.console.enabled", "true");
        }
    }
}
