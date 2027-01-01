package de.vptr.nucleus.app;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaAccess.Predicates.target;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.equivalentTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.nameMatching;
import static com.tngtech.archunit.core.domain.properties.HasOwner.Predicates.With.owner;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.UriInfo;

import org.jboss.resteasy.reactive.RestPath;
import org.junit.jupiter.api.Test;

import com.tngtech.archunit.lang.ArchRule;

import de.vptr.nucleus.app.fixture.RequestBoundaryFixture;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;

/**
 * No later code may build a link from what the request says about its own address, take the request path from anywhere
 * but {@link PathFilter}, serve anything but reads, or define a route, which would skip the filters of Quarkus REST.
 * This catches the usual ways to do so, not every one: a header read by hand or a relative redirect, for example,
 * passes.
 */
class RequestBoundaryTest {

    private static final String LINKS_ARE_CONFIGURED = "a link is built from publicUrl, never from the request";

    private static final ArchRule NO_URI_INFO =
            noClasses().should().dependOnClassesThat().areAssignableTo(UriInfo.class).because(LINKS_ARE_CONFIGURED);

    private static final ArchRule NO_REQUEST_AUTHORITY =
            noClasses().should()
                    .accessTargetWhere(target(owner(assignableTo(HttpServerRequest.class)))
                            .and(target(nameMatching("authority|host|absoluteURI|scheme"))))
                    .because(LINKS_ARE_CONFIGURED);

    private static final ArchRule NO_WRITES = noClasses().should().dependOnClassesThat()
            .belongToAnyOf(POST.class, PUT.class, PATCH.class, DELETE.class, HttpMethod.class)
            .because("clients only read (ADR-5); exempt a justified exception by name, in this rule");

    private static final ArchRule NO_UNCHECKED_PATH =
            noClasses().that().doNotHaveFullyQualifiedName(PathFilter.class.getName()).should()
                    .accessTargetWhere(
                            target(owner(assignableTo(HttpServerRequest.class))).and(target(nameMatching("path|uri"))))
                    .orShould()
                    .accessTargetWhere(target(owner(assignableTo(RoutingContext.class)))
                            .and(target(nameMatching("normalizedPath|pathParams?"))))
                    .orShould().dependOnClassesThat().belongToAnyOf(PathParam.class, RestPath.class)
                    .because("a request path is taken from PathFilter, which checks it");

    /** No route or filter of its own, and of vertx-web only {@code RoutingContext}, for what ADR-10 names. */
    private static final ArchRule NO_ROUTES = noClasses().should()
            .dependOnClassesThat(resideInAPackage("io.vertx.ext.web..").and(not(equivalentTo(RoutingContext.class)))
                    .or(resideInAnyPackage("io.quarkus.vertx.web..", "io.quarkus.vertx.http.runtime.filters..")))
            .because("a route or a filter of its own skips HostFilter and PathFilter, and of vertx-web "
                    + "only RoutingContext is allowed (ADR-10)");

    @Test
    void productionCodeKeepsToTheBoundary() {
        Fence.assertProductionKeeps(NO_URI_INFO);
        Fence.assertProductionKeeps(NO_REQUEST_AUTHORITY);
        Fence.assertProductionKeeps(NO_WRITES);
        Fence.assertProductionKeeps(NO_UNCHECKED_PATH);
        Fence.assertProductionKeeps(NO_ROUTES);
    }

    @Test
    void ruleCatchesUriInfo() {
        Fence.assertCatches(NO_URI_INFO, RequestBoundaryFixture.class, "uriInfo", "uriInfoViaSubtype");
    }

    @Test
    void ruleCatchesRequestAuthority() {
        Fence.assertCatches(NO_REQUEST_AUTHORITY, RequestBoundaryFixture.class, "authority", "host", "absoluteUri",
                "scheme", "schemeViaSubtype", "schemeViaReference");
    }

    @Test
    void ruleCatchesUncheckedPath() {
        Fence.assertCatches(NO_UNCHECKED_PATH, RequestBoundaryFixture.class, "path", "uri", "pathViaSubtype",
                "uriViaReference", "normalizedPath", "contextPathParam", "contextPathParams", "pathParam", "restPath");
    }

    @Test
    void ruleCatchesRoutes() {
        Fence.assertCatches(NO_ROUTES, RequestBoundaryFixture.class, "router", "route", "routeViaContext",
                "routeHandler", "sessionViaContext", "filters");
    }

    @Test
    void ruleCatchesWrites() {
        Fence.assertCatches(NO_WRITES, RequestBoundaryFixture.class, "post", "put", "patch", "delete");
        Fence.assertCatches(NO_WRITES, RequestBoundaryFixture.Custom.class);
    }
}
