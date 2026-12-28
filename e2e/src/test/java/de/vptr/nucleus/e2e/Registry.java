package de.vptr.nucleus.e2e;

import java.io.IOException;

import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * The container that runs {@link TlsPipe}, as {@code registry}: the address under which the clients of a package
 * registry reach nucleus, whose links to them are {@code https}. Container clients reach the image repositories by
 * further names of it, since a registry is a host. Its key is made for this run.
 */
final class Registry {

    static final String ADDRESS = "registry:" + TlsPipe.PORT;

    /** The host of the OCI repositories that are read without a token. */
    static final String IMAGES = "images:" + TlsPipe.PORT;

    /** The host of one OCI repository that needs a token and one that does not. */
    static final String MIXED = "mixed:" + TlsPipe.PORT;

    /** The host of an OCI repository at the root. */
    static final String MIRROR = "mirror:" + TlsPipe.PORT;

    /** The host of an OCI repository at the root that needs a token. */
    static final String MIRROR_RESTRICTED = "mirror-restricted:" + TlsPipe.PORT;

    private final String certificate;

    /** Takes the network in which nucleus runs. */
    Registry(final Network network) throws IOException, InterruptedException {
        final var names = new String[] { "registry", "images", "mixed", "mirror", "mirror-restricted" };
        final var key = TlsKey.of(names);
        this.certificate = key.certificate();
        Containers.start(key.server(network, TlsPipe.class, "nucleus", "8080").withNetworkAliases(names)
                .waitingFor(Wait.forSuccessfulCommand("bash -c ': </dev/tcp/127.0.0.1/" + TlsPipe.PORT + "'")));
    }

    /** Returns the pipe's certificate as PEM. */
    String certificate() {
        return this.certificate;
    }
}
