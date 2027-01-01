package de.vptr.nucleus.app;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.equivalentTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;

import org.junit.jupiter.api.Test;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;

import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.fixture.MutinyViaVarFixture;
import de.vptr.nucleus.app.fixture.ThreadingFixture;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.common.annotation.NonBlocking;
import io.smallrye.common.annotation.RunOnVirtualThread;

/**
 * Blocking code on virtual threads is the settled threading model. So production code must not depend on Mutiny, every
 * resource method and locator runs on a virtual thread and returns nothing reactive, no code chooses another thread,
 * and of Netty only {@code FillResponder} wraps a buffer. ArchUnit reads bytecode dependencies, which an import ban
 * would miss: fully qualified names and inferred types. This catches the usual ways around the model, not every one: a
 * resource method that inherits its {@code @GET} from an interface, and Vert.x core called without awaiting it, for
 * example, pass.
 */
class ThreadingModelTest {

    private static final DescribedPredicate<JavaMethod> RESOURCE_METHODS =
            DescribedPredicate.describe("are resource methods or locators",
                    method -> method.isMetaAnnotatedWith(HttpMethod.class) || method.isAnnotatedWith(Path.class));

    /** Defined once, as are the rules below; the production scan and the fixture check both evaluate them. */
    private static final ArchRule NO_MUTINY =
            noClasses().should().dependOnClassesThat().resideInAnyPackage("io.smallrye.mutiny..", "io.vertx.mutiny..")
                    .because("blocking code runs on virtual threads; Mutiny must not mix in");

    private static final ArchRule IN_OUR_PACKAGE = classes().should().resideInAPackage("de.vptr.nucleus..")
            .because("the rules and the tools that go by package would miss any other class");

    private static final ArchRule ON_VIRTUAL_THREADS =
            methods().that(RESOURCE_METHODS).should().beAnnotatedWith(RunOnVirtualThread.class).orShould()
                    .beDeclaredInClassesThat().areAnnotatedWith(RunOnVirtualThread.class)
                    .because("a resource method blocks, which only a virtual thread may do");

    private static final ArchRule NO_OTHER_DISPATCH =
            noClasses().should().dependOnClassesThat().belongToAnyOf(NonBlocking.class, Blocking.class)
                    .because("code runs on virtual threads, never on the event loop or a worker pool");

    private static final ArchRule NO_REACTIVE_RETURNS = noMethods().that(RESOURCE_METHODS).should()
            .haveRawReturnType(assignableTo(CompletionStage.class).or(assignableTo(Flow.Publisher.class))
                    .or(assignableTo("org.reactivestreams.Publisher")))
            .because("a resource method blocks until its answer is there");

    private static final ArchRule NETTY_IN_FILL_RESPONDER_ONLY = noClasses().that()
            .doNotHaveFullyQualifiedName(FillResponder.class.getName()).should().dependOnClassesThat()
            .resideInAPackage("io.netty..").because("only FillResponder uses Netty, to send a buffer without a copy");

    private static final ArchRule NO_OTHER_NETTY = noClasses().should()
            .dependOnClassesThat(resideInAPackage("io.netty..")
                    .and(not(equivalentTo(Unpooled.class).or(equivalentTo(ByteBuf.class)))))
            .because("of Netty, only Unpooled and its ByteBuf are used, to send a buffer without a copy");

    @Test
    void productionCodeKeepsToVirtualThreads() {
        Fence.assertProductionKeeps(NO_MUTINY);
        Fence.assertProductionKeeps(IN_OUR_PACKAGE);
        Fence.assertProductionKeeps(ON_VIRTUAL_THREADS);
        Fence.assertProductionKeeps(NO_OTHER_DISPATCH);
        Fence.assertProductionKeeps(NO_REACTIVE_RETURNS);
        Fence.assertProductionKeeps(NETTY_IN_FILL_RESPONDER_ONLY);
        Fence.assertProductionKeeps(NO_OTHER_NETTY);
    }

    @Test
    void ruleCatchesMutinyReachedWithoutImport() {
        Fence.assertCatches(NO_MUTINY, MutinyViaVarFixture.class, "shout");
    }

    @Test
    void ruleCatchesClassesElsewhere() {
        Fence.assertCatches(IN_OUR_PACKAGE, RunOnVirtualThread.class);
    }

    @Test
    void ruleCatchesResourceMethodsOffVirtualThreads() {
        Fence.assertCatches(ON_VIRTUAL_THREADS, ThreadingFixture.class, "get", "locator", "completionStage",
                "completableFuture", "flowPublisher", "publisher", "nonBlocking", "blocking");
        final var annotatedClass = new ClassFileImporter().importClasses(ThreadingFixture.OnVirtualThreads.class);
        assertDoesNotThrow(() -> ON_VIRTUAL_THREADS.check(annotatedClass));
    }

    @Test
    void ruleCatchesOtherDispatch() {
        Fence.assertCatches(NO_OTHER_DISPATCH, ThreadingFixture.class, "nonBlocking", "blocking");
    }

    @Test
    void ruleCatchesReactiveReturns() {
        Fence.assertCatches(NO_REACTIVE_RETURNS, ThreadingFixture.class, "completionStage", "completableFuture",
                "flowPublisher", "publisher");
    }

    @Test
    void ruleCatchesNetty() {
        Fence.assertCatches(NETTY_IN_FILL_RESPONDER_ONLY, ThreadingFixture.class, "unpooled", "otherNetty");
        Fence.assertCatches(NO_OTHER_NETTY, ThreadingFixture.class, "otherNetty");
    }

    @Test
    void scanReachesNettyInTheApplication() {
        Fence.assertScanReaches(resideInAPackage("io.netty.."), FillResponder.class);
    }
}
