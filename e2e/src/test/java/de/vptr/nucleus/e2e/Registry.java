package de.vptr.nucleus.e2e;

import java.io.IOException;

import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * The container that runs {@link TlsPipe}, as {@code registry}: the address under which the clients of a package
 * registry reach nucleus, whose links to them are {@code https}. Its key is made for this run.
 */
final class Registry {

    static final String ADDRESS = "registry:" + TlsPipe.PORT;

    private final String certificate;

    /** Takes the network in which nucleus runs. */
    Registry(final Network network) throws IOException, InterruptedException {
        final var key = TlsKey.of("registry");
        this.certificate = key.certificate();
        Containers.start(key.server(network, TlsPipe.class, "nucleus", "8080").withNetworkAliases("registry")
                .waitingFor(Wait.forSuccessfulCommand("bash -c ': </dev/tcp/127.0.0.1/" + TlsPipe.PORT + "'")));
    }

    /** Returns the pipe's certificate as PEM. */
    String certificate() {
        return this.certificate;
    }
}
