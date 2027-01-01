package de.vptr.nucleus.app;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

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
 * Outside {@code core}'s {@code upstream} package, upstreams are asked only through {@link UpstreamClient}, which
 * checks the address that it connects to, limits where a redirect leads and keeps a login to its host. Nothing outside
 * that package uses the client itself either: adapters ask through {@code Mirrors}. This catches the usual ways around
 * it, not every one: a datagram socket, a program that nucleus starts or a {@link URL} that {@code URI.toURL()} makes
 * and that is only handed on, for example, passes. So does every client that the rule does not name.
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

    /** {@code SMALL_BODY} may be used: the compiler inlines it, which leaves no dependency. */
    private static final ArchRule ADAPTERS_ASK_THROUGH_MIRRORS =
            noClasses().that().resideOutsideOfPackage("de.vptr.nucleus.core.upstream").should().dependOnClassesThat()
                    .belongToAnyOf(UpstreamClient.class).because(
                            "an adapter asks through Mirrors, which goes on to the next mirror and names the upstream");

    @Test
    void productionCodeAsksThroughTheUpstreamClient() {
        Fence.assertProductionKeeps(NO_UNCHECKED_CLIENTS);
        Fence.assertProductionKeeps(ADAPTERS_ASK_THROUGH_MIRRORS);
    }

    @Test
    void ruleCatchesUncheckedClients() {
        Fence.assertCatches(NO_UNCHECKED_CLIENTS, UpstreamFixture.class, "jdkClient", "url", "urlConnectionViaSubtype",
                "socket", "socketFactory", "sslSocketFactory", "channel", "asynchronousChannel", "apacheClient",
                "vertxClient", "vertxNetClient", "nettyClient", "jaxRsClient");
    }

    @Test
    void ruleCatchesTheClientOutsideItsPackage() {
        // smallBody is left out: that the rule does not report it is checked too.
        Fence.assertCatches(ADAPTERS_ASK_THROUGH_MIRRORS, UpstreamFixture.class, "upstreamClient");
    }

    @Test
    void scanReachesTheClientInCore() {
        Fence.assertScanReaches(UNCHECKED_CLIENTS, UpstreamClient.class);
    }
}
