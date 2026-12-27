package de.vptr.nucleus.app;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;

/**
 * The checks of a fence: production code keeps the rule, the rule catches a deliberate violation, and the scan of
 * production code reaches what the rule exempts.
 */
final class Fence {

    private Fence() {
    }

    static void assertProductionKeeps(final ArchRule rule) {
        final var production = production();
        assertDoesNotThrow(() -> rule.check(production));
    }

    /** The production classes of both modules. */
    static JavaClasses production() {
        return new ClassFileImporter().withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("de.vptr.nucleus");
    }

    /** Checks that the scan of production code reaches each of these classes, which use what the fence bans. */
    static void assertScanReaches(final DescribedPredicate<JavaClass> used, final Class<?>... classes) {
        final var everywhere = noClasses().should().dependOnClassesThat(used);
        final var production = production();
        final var violation = assertThrows(AssertionError.class, () -> everywhere.check(production));
        final var message = String.valueOf(violation.getMessage());
        for (final var reached : classes) {
            assertTrue(message.contains(reached.getName()), message);
        }
    }

    /** Checks that the rule reports the fixture and, of its methods, exactly these. */
    static void assertCatches(final ArchRule rule, final Class<?> fixture, final String... methods) {
        final var classes = new ClassFileImporter().importClasses(fixture);
        final var violation = assertThrows(AssertionError.class, () -> rule.check(classes));
        final var message = String.valueOf(violation.getMessage());
        assertEquals(Set.of(methods), Arrays.stream(fixture.getDeclaredMethods()).map(Method::getName)
                .filter(name -> message.contains(fixture.getName() + "." + name + "(")).collect(Collectors.toSet()),
                message);
    }
}
