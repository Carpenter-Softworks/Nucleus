package de.vptr.nucleus.app;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaAccess.Predicates.target;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.name;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.nameMatching;
import static com.tngtech.archunit.core.domain.properties.HasOwner.Predicates.With.owner;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchRule;

import de.vptr.nucleus.app.fill.FillProducer;
import de.vptr.nucleus.app.fixture.ArchitectureFixture;
import de.vptr.nucleus.app.fixture.apt.AptFixture;
import de.vptr.nucleus.app.fixture.npm.NpmFixture;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.store.FileOpsFixture;
import de.vptr.nucleus.core.store.ListedDigests;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.store.StagedBlob;
import de.vptr.nucleus.elsewhere.ElsewhereFixture;
import io.quarkus.qute.RawString;

/**
 * Every class is below {@code de.vptr.nucleus.app} or {@code de.vptr.nucleus.core}. The packages of the formats stay
 * apart, and no packages form a cycle. Formats reach the store only through its front, few classes delete files, one
 * makes the parse places, and no code uses Qute's {@code RawString}. This catches the usual ways to break this, not
 * every one: a class of {@code app} in a package of {@code core}, whose exemptions it then has, or a file that is
 * replaced by a move, for example, passes.
 */
class ArchitectureTest {

    private static final String STORE = "de.vptr.nucleus.core.store.";

    /** A package of a format, in either module; the format is what the slices go by. */
    private static final String A_FORMAT = "de.vptr.nucleus..("
            + Arrays.stream(Format.values()).map(Format::toString).collect(Collectors.joining("|")) + ")..";

    private static final ArchRule IN_OUR_PACKAGES = classes().should().resideInAPackage("de.vptr.nucleus.(app|core)..")
            .because("the rules and the tools that go by package would miss any other class");

    private static final ArchRule FORMATS_STAY_APART = slices().matching(A_FORMAT).should().notDependOnEachOther()
            .because("a format is changed without a look at the others");

    private static final ArchRule NO_CYCLES = slices().matching("de.vptr.nucleus.(**)").should().beFreeOfCycles()
            .because("packages in a cycle cannot be understood or changed one at a time");

    /** {@code ListedDigests} is allowed: apt's adapter records there what its indexes list (ADR-38). */
    private static final ArchRule FORMATS_USE_THE_FRONT_OF_THE_STORE =
            noClasses().that().resideInAPackage(A_FORMAT).should()
                    .dependOnClassesThat(resideInAPackage("de.vptr.nucleus.(app|core).store..")
                            .and(not(belongToAnyOf(Resource.class, ResourceKey.class, ListedDigests.class))))
                    .because("a format names what it wants, and the fill reads and writes the store");

    private static final ArchRule FEW_DELETE_FILES = noClasses().that().doNotHaveFullyQualifiedName(STORE + "FileOps")
            .and().doNotHaveFullyQualifiedName(StagedBlob.class.getName()).should()
            .accessTargetWhere(
                    target(owner(belongToAnyOf(Files.class, StandardOpenOption.class).or(assignableTo(File.class))))
                            .and(target(nameMatching("delete|deleteIfExists|deleteOnExit|DELETE_ON_CLOSE"))))
            .because("files are deleted by FileOps, and by StagedBlob for its own staged file");

    private static final ArchRule ONLY_SPACE_AND_RECOVERY_DELETE = noClasses().that()
            .doNotHaveFullyQualifiedName(STORE + "Space").and().doNotHaveFullyQualifiedName(STORE + "Recovery").should()
            .accessTargetWhere(target(owner(assignableTo(STORE + "FileOps"))).and(target(name("delete"))))
            .because("only Space deletes blobs while nucleus runs, and only Recovery at start");

    private static final ArchRule ONE_SET_OF_PARSE_PLACES =
            noClasses().that().doNotHaveFullyQualifiedName(FillProducer.class.getName()).should()
                    .accessTargetWhere(target(owner(assignableTo(ParsePlaces.class))).and(target(name("<init>"))))
                    .because("all formats share the processors, so they share one set of places");

    private static final ArchRule NO_RAW_STRING = noClasses().should().dependOnClassesThat()
            .belongToAnyOf(RawString.class).because("it switches off Qute's escaping");

    @Test
    void productionCodeKeepsTheArchitecture() {
        Fence.assertProductionKeeps(IN_OUR_PACKAGES);
        Fence.assertProductionKeeps(FORMATS_STAY_APART);
        Fence.assertProductionKeeps(NO_CYCLES);
        Fence.assertProductionKeeps(FORMATS_USE_THE_FRONT_OF_THE_STORE);
        Fence.assertProductionKeeps(FEW_DELETE_FILES);
        Fence.assertProductionKeeps(ONLY_SPACE_AND_RECOVERY_DELETE);
        Fence.assertProductionKeeps(ONE_SET_OF_PARSE_PLACES);
        Fence.assertProductionKeeps(NO_RAW_STRING);
    }

    /** A format whose package had another name would escape the rules on formats without a word. */
    @Test
    void everyFormatHasItsPackages() {
        // A package-info that was left behind is no sign of the format's classes.
        final var packages = Fence.PRODUCTION.stream().filter(type -> !"package-info".equals(type.getSimpleName()))
                .map(JavaClass::getPackageName).collect(Collectors.toSet());
        for (final var format : Format.values()) {
            assertTrue(packages.contains("de.vptr.nucleus.core." + format), "core." + format);
            assertTrue(packages.contains("de.vptr.nucleus.app." + format), "app." + format);
        }
    }

    @Test
    void ruleCatchesClassesElsewhere() {
        Fence.assertCatches(IN_OUR_PACKAGES, ElsewhereFixture.class);
    }

    @Test
    void ruleCatchesFormatsUsingEachOther() {
        Fence.assertCatchesAcross(FORMATS_STAY_APART, AptFixture.class, NpmFixture.class);
    }

    @Test
    void ruleCatchesCycles() {
        Fence.assertCatchesAcross(NO_CYCLES, AptFixture.class, NpmFixture.class);
    }

    @Test
    void ruleCatchesFormatsInTheStore() {
        // resource, resourceKey and listedDigests are left out: that the rule does not report them is checked too.
        Fence.assertCatches(FORMATS_USE_THE_FRONT_OF_THE_STORE, AptFixture.class, "blobStore", "cacheIndex", "catalog",
                "storeThreads");
    }

    @Test
    void ruleCatchesDeletions() {
        Fence.assertCatches(FEW_DELETE_FILES, ArchitectureFixture.class, "delete", "deleteIfExists", "fileDelete",
                "deleteOnExit", "deleteOnClose", "deleteViaReference");
    }

    @Test
    void ruleCatchesRemovalFromTheStore() {
        Fence.assertCatches(ONLY_SPACE_AND_RECOVERY_DELETE, FileOpsFixture.class, "deletion");
    }

    @Test
    void ruleCatchesFurtherParsePlaces() {
        Fence.assertCatches(ONE_SET_OF_PARSE_PLACES, ArchitectureFixture.class, "parsePlaces",
                "parsePlacesViaReference");
    }

    @Test
    void ruleCatchesRawString() {
        Fence.assertCatches(NO_RAW_STRING, ArchitectureFixture.class, "rawString");
    }
}
