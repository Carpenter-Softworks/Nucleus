package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.DockerImageName;

/**
 * A container in the isolated network has no way out: no default route, and no address of this machine to reach. The
 * ordinary network is the control, which shows that both checks find what they look for.
 */
class IsolationIT {

    @Test
    void isolatedNetworkHasNoWayOut() throws IOException, InterruptedException {
        try (var network = IsolatedNetwork.create(); var container = start(network)) {
            final var defaultRoute = hasDefaultRoute(container);
            final var addresses = hostAddressesIn(network);

            assertAll(() -> assertFalse(defaultRoute, "the container has a default route"),
                    () -> assertEquals(List.of(), addresses, "this machine has an address in the network"));
        }
    }

    @Test
    void ordinaryNetworkLeadsOut() throws IOException, InterruptedException {
        try (var network = Network.newNetwork(); var container = start(network)) {
            final var defaultRoute = hasDefaultRoute(container);
            final var addresses = hostAddressesIn(network);

            assertAll(() -> assertTrue(defaultRoute, "the container has no default route"),
                    () -> assertFalse(addresses.isEmpty(), "this machine has no address in the network"));
        }
    }

    private static GenericContainer<?> start(final Network network) {
        final var container = new GenericContainer<>(DockerImageName.parse(Images.of("jre"))).withNetwork(network)
                .withCommand("sleep", "infinity");
        container.start();
        return container;
    }

    private static boolean hasDefaultRoute(final GenericContainer<?> container)
            throws IOException, InterruptedException {
        final var result = container.execInContainer("cat", "/proc/net/route");
        assertEquals(0, result.getExitCode(), result.getStderr());
        // Interface, destination, gateway, flags, two counters, metric, mask; the first line names them.
        final var routes = result.getStdout().lines().skip(1).map(line -> line.split("\\s+")).toList();
        assertFalse(routes.isEmpty(), "not even a route to the network itself");
        return routes.stream().anyMatch(route -> "00000000".equals(route[1]) && "00000000".equals(route[7]));
    }

    /** Returns the addresses of this machine's interfaces that lie in a subnet of the network. */
    private static List<InetAddress> hostAddressesIn(final Network network) throws IOException {
        final var subnets = DockerClientFactory.instance().client().inspectNetworkCmd().withNetworkId(network.getId())
                .exec().getIpam().getConfig();
        assertFalse(subnets.isEmpty(), "the network has no subnet");
        return NetworkInterface.networkInterfaces().flatMap(NetworkInterface::inetAddresses)
                .filter(address -> subnets.stream().anyMatch(subnet -> contains(subnet.getSubnet(), address))).toList();
    }

    private static boolean contains(final String subnet, final InetAddress address) {
        final var slash = subnet.indexOf('/');
        final var prefix = InetAddress.ofLiteral(subnet.substring(0, slash)).getAddress();
        final var other = address.getAddress();
        final var hostBits = prefix.length * Byte.SIZE - Integer.parseInt(subnet.substring(slash + 1));
        return prefix.length == other.length
                && new BigInteger(1, prefix).shiftRight(hostBits).equals(new BigInteger(1, other).shiftRight(hostBits));
    }
}
