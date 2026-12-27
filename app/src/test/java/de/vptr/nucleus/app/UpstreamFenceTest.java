package de.vptr.nucleus.app;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.SocketChannel;

import org.junit.jupiter.api.Test;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchRule;

import de.vptr.nucleus.app.fixture.UpstreamFixture;
import de.vptr.nucleus.core.upstream.UpstreamClient;
import io.vertx.core.http.HttpClient;
import io.vertx.core.net.NetClient;

/**
 * Upstreams are asked only through {@link UpstreamClient}, which checks the address that it connects to, limits where a
 * redirect leads and keeps a login to its host. This catches the usual ways around it, not every one: a datagram socket
 * or a program that nucleus starts, for example, passes. So does the client of an extension that is not among the
 * dependencies yet.
 */
class UpstreamFenceTest {

    private static final DescribedPredicate<JavaClass> UNCHECKED_CLIENTS = resideInAnyPackage("java.net.http..",
            "javax.net..", "org.apache.hc..", "io.netty.bootstrap..", "jakarta.ws.rs.client..")
            .or(belongToAnyOf(URL.class, Socket.class)).or(assignableTo(URLConnection.class))
            .or(assignableTo(SocketChannel.class)).or(assignableTo(AsynchronousSocketChannel.class))
            .or(assignableTo(HttpClient.class)).or(assignableTo(NetClient.class));

    private static final ArchRule NO_UNCHECKED_CLIENTS = noClasses().that()
            .resideOutsideOfPackage("de.vptr.nucleus.core.upstream").should().dependOnClassesThat(UNCHECKED_CLIENTS)
            .because("every request to an upstream goes through UpstreamClient, which checks where it goes (ADR-21)");

    @Test
    void productionCodeAsksThroughTheUpstreamClient() {
        Fence.assertProductionKeeps(NO_UNCHECKED_CLIENTS);
    }

    @Test
    void ruleCatchesUncheckedClients() {
        Fence.assertCatches(NO_UNCHECKED_CLIENTS, UpstreamFixture.class, "jdkClient", "url", "urlConnection", "socket",
                "socketFactory", "channel", "asynchronousChannel", "apacheClient", "vertxClient", "vertxNetClient",
                "nettyClient", "jaxRsClient");
    }

    /** The upstream client breaks the rule too, so this shows that the scan of production code reaches it. */
    @Test
    void scanReachesTheClientInCore() {
        final var everywhere = noClasses().should().dependOnClassesThat(UNCHECKED_CLIENTS);
        final var violation =
                assertThrows(AssertionError.class, () -> everywhere.check(Fence.production())).getMessage();
        assertTrue(String.valueOf(violation).contains(UpstreamClient.class.getName()), violation);
    }
}
