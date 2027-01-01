package de.vptr.nucleus.app;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.net.URL;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;

import de.vptr.nucleus.core.upstream.UpstreamClient;

/**
 * The checks of a fence: production code keeps the rule, the rule catches a deliberate violation, and the scan of
 * production code reaches what the rule exempts.
 */
final class Fence {

    /**
     * The production classes of both modules: all class files in the places that one class of each comes from, a
     * directory or a JAR. By location, so that a class in a package of its own is read too. A further module is added
     * here.
     */
    static final JavaClasses PRODUCTION =
            new ClassFileImporter().importUrls(List.of(location(PathFilter.class), location(UpstreamClient.class)));

    private Fence() {
    }

    static void assertProductionKeeps(final ArchRule rule) {
        assertDoesNotThrow(() -> rule.check(PRODUCTION));
    }

    private static URL location(final Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation();
    }

    /** Checks that the scan of production code reaches each of these classes, which use what the fence bans. */
    static void assertScanReaches(final DescribedPredicate<JavaClass> used, final Class<?>... classes) {
        final var everywhere = noClasses().should().dependOnClassesThat(used);
        assertNames(violation(everywhere, PRODUCTION), classes);
    }

    /** Checks a rule that takes several classes at once, as one on slices: its report names each of the fixtures. */
    static void assertCatchesAcross(final ArchRule rule, final Class<?>... fixtures) {
        assertNames(violation(rule, new ClassFileImporter().importClasses(fixtures)), fixtures);
    }

    private static String violation(final ArchRule rule, final JavaClasses classes) {
        return String.valueOf(assertThrows(AssertionError.class, () -> rule.check(classes)).getMessage());
    }

    private static void assertNames(final String message, final Class<?>... classes) {
        for (final var named : classes) {
            assertTrue(message.contains(named.getName()), message);
        }
    }

    /** Checks that the rule reports the fixture and, of its methods, exactly these. */
    static void assertCatches(final ArchRule rule, final Class<?> fixture, final String... methods) {
        final var message = violation(rule, new ClassFileImporter().importClasses(fixture));
        assertNames(message, fixture);
        assertEquals(Set.of(methods), Arrays.stream(fixture.getDeclaredMethods()).map(Method::getName)
                .filter(name -> message.contains(fixture.getName() + "." + name + "(")).collect(Collectors.toSet()),
                message);
    }
}
