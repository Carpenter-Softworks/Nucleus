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

/** A store that refuses to open stops the start, which shows that it is opened then. */
@QuarkusMainTest
@TestProfile(RefusedStoreStartupTest.EmptyDatabase.class)
class RefusedStoreStartupTest {

    /** On a thread of its own, since a start that wrongly succeeds runs on and ignores an interrupt. */
    @Test
    @Timeout(value = 20, threadMode = ThreadMode.SEPARATE_THREAD)
    void stopsWithTheProblem(final QuarkusMainLauncher launcher) {
        final var result = launcher.launch();
        assertEquals(1, result.exitCode());
        assertTrue(result.getOutput().contains("The store directory holds content, but no store was ever opened"),
                result::getOutput);
    }

    /**
     * A store with content, and a schema of its own that stays empty whatever other tests recorded. The test setup
     * turns the console log off, but the problem is reported there.
     */
    @SuppressWarnings("PMD.PublicMemberInNonPublicType") // Quarkus needs its public constructor
    public static class EmptyDatabase implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("nucleus.config.file", "target/test-classes/refused-store.yaml",
                    "quarkus.log.console.enabled", "true", "quarkus.flyway.schemas", "refused_store",
                    "quarkus.datasource.jdbc.new-connection-sql", "SET search_path TO refused_store");
        }
    }
}
