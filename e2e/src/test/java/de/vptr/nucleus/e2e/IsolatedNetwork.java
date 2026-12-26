package de.vptr.nucleus.e2e;

import java.util.Map;

import org.testcontainers.containers.Network;

/**
 * A network whose containers reach each other by alias and nothing else. Internal alone is not enough: the host would
 * keep an address on the bridge, and a container would reach what listens on it. Docker's isolated gateway mode takes
 * that address away. The tests reach such a container through Docker only.
 */
final class IsolatedNetwork {

    private IsolatedNetwork() {
    }

    static Network create() {
        return Network.builder().createNetworkCmdModifier(command -> command.withInternal(true)
                .withOptions(Map.of("com.docker.network.bridge.gateway_mode_ipv4", "isolated"))).build();
    }
}
