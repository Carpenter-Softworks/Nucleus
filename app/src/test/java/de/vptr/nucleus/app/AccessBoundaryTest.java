package de.vptr.nucleus.app;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.equivalentTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import java.sql.SQLException;

import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.HttpHeaders;

import org.junit.jupiter.api.Test;

import com.tngtech.archunit.lang.ArchRule;

import de.vptr.nucleus.app.fixture.AccessBoundaryFixture;
import de.vptr.nucleus.app.fixture.CatalogBoundaryFixture;
import de.vptr.nucleus.app.fixture.SqlFixture;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.fill.BlobReader;
import de.vptr.nucleus.core.fill.BlobRequest;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.Catalog;
import de.vptr.nucleus.core.store.CatalogIndex;
import io.vertx.ext.web.RoutingContext;

/**
 * No later code may answer a request without {@link AccessCheck}, reach cached content past it, show what the index
 * holds outside the web UI or without the marks of the deny rules, or use SQL outside {@code app.store}. The first rule
 * looks at a class as a whole: an endpoint with one method that calls the check and another that does not passes. This
 * catches the usual ways, not every one: a filter that answers or SQL on the index's tables inside {@code app.store},
 * for example, passes. {@link RequestBoundaryTest} bans routes.
 *
 * <p>
 * An endpoint that serves no repository, such as a health check, is exempted by name in that rule, with
 * {@code .and().doNotHaveFullyQualifiedName(...)} and the reason in its {@code because}. There is none yet.
 */
class AccessBoundaryTest {

    private static final ArchRule ENDPOINTS_CHECK_ACCESS = classes()
            .that().areAnnotatedWith(Path.class).should().callMethod(AccessCheck.class, "check", RoutingContext.class,
                    HttpHeaders.class, Repository.class, String.class)
            .because("an endpoint asks who may read the repository (ADR-26)");

    private static final ArchRule CACHE_STAYS_BEHIND_THE_GRANT = noClasses().that()
            .resideInAPackage("de.vptr.nucleus.app..").and()
            .resideOutsideOfPackages("de.vptr.nucleus.app.fill", "de.vptr.nucleus.app.store").should()
            .dependOnClassesThat(belongToAnyOf(CacheFills.class, BlobRequest.class, BlobReader.class, BlobStore.class)
                    .or(assignableTo(CacheIndex.class)))
            .because("cached content goes out through FillResponder only, which needs a grant (ADR-26)");

    /** {@code SQLException} alone is allowed: a log line takes the SQL state from it. */
    private static final ArchRule SQL_STAYS_IN_THE_STORE =
            noClasses().that().resideOutsideOfPackage("de.vptr.nucleus.app.store").should()
                    .dependOnClassesThat(resideInAnyPackage("java.sql..", "javax.sql..", "io.agroal..",
                            "io.quarkus.agroal..", "org.postgresql..", "org.flywaydb..", "io.quarkus.flyway..")
                            .and(not(equivalentTo(SQLException.class))))
                    .because("only app.store reaches the database");

    private static final ArchRule CATALOG_IS_FOR_THE_UI = noClasses().that().resideInAPackage("de.vptr.nucleus.app..")
            .and().resideOutsideOfPackages("de.vptr.nucleus.app.ui", "de.vptr.nucleus.app.store").should()
            .dependOnClassesThat(belongToAnyOf(Catalog.class, CatalogIndex.class).or(assignableTo(CatalogIndex.class)))
            .because("what the index holds of every repository is shown by the web UI only, behind its login (ADR-37)");

    /** The nested records of the port are not assignable to it, so the UI may still use them. */
    private static final ArchRule CATALOG_PORT_STAYS_IN_THE_STORE = noClasses().that()
            .resideInAPackage("de.vptr.nucleus.app..").and().resideOutsideOfPackage("de.vptr.nucleus.app.store")
            .should().dependOnClassesThat(assignableTo(CatalogIndex.class))
            .because("only Catalog marks what a deny rule covers (ADR-24)");

    @Test
    void productionCodeKeepsToTheBoundary() {
        Fence.assertProductionKeeps(ENDPOINTS_CHECK_ACCESS);
        Fence.assertProductionKeeps(CACHE_STAYS_BEHIND_THE_GRANT);
        Fence.assertProductionKeeps(SQL_STAYS_IN_THE_STORE);
        Fence.assertProductionKeeps(CATALOG_IS_FOR_THE_UI);
        Fence.assertProductionKeeps(CATALOG_PORT_STAYS_IN_THE_STORE);
    }

    @Test
    void ruleCatchesEndpointWithoutCheck() {
        // The violation is the class's, and lists what its methods call instead. A rule that matched no class would
        // fail too, but name none of them.
        Fence.assertCatches(ENDPOINTS_CHECK_ACCESS, LinkResource.class, "link");
    }

    @Test
    void ruleCatchesCacheUse() {
        Fence.assertCatches(CACHE_STAYS_BEHIND_THE_GRANT, AccessBoundaryFixture.class, "cacheFills", "blobRequest",
                "blobReader", "blobStore", "cacheIndex", "cacheIndexViaSubtype");
    }

    @Test
    void ruleCatchesCatalogUse() {
        Fence.assertCatches(CATALOG_IS_FOR_THE_UI, CatalogBoundaryFixture.class, "catalog", "listing", "catalogIndex",
                "holding", "catalogIndexViaSubtype");
    }

    @Test
    void ruleCatchesCatalogPortUse() {
        // The others use the catalog or a record of the port, which the rule above covers.
        Fence.assertCatches(CATALOG_PORT_STAYS_IN_THE_STORE, CatalogBoundaryFixture.class, "catalogIndex",
                "catalogIndexViaSubtype");
    }

    @Test
    void ruleCatchesSql() {
        // sqlException is left out: that the rule does not report it is checked too.
        Fence.assertCatches(SQL_STAYS_IN_THE_STORE, SqlFixture.class, "dataSource", "agroalDataSource", "connection",
                "connectionViaInference", "driver", "migrations", "quarkusAgroal", "quarkusFlyway",
                "sqlExceptionSubtype");
    }
}
