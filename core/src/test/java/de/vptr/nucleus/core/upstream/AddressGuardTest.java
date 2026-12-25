package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
class AddressGuardTest {

    private static InetAddress[] addresses(final String... literals) {
        return List.of(literals).stream().map(InetAddress::ofLiteral).toArray(InetAddress[]::new);
    }

    private static InetAddress[] twentyAddresses() {
        return addresses(IntStream.rangeClosed(1, 20).mapToObj(i -> "93.184.216." + i).toArray(String[]::new));
    }

    @Test
    void handsOverTheFirstSixteen() throws IOException {
        final var found = twentyAddresses();

        assertArrayEquals(Arrays.copyOf(found, 16), new AddressGuard(host -> found, List.of()).resolve("up.test"));
    }

    @Test
    void refusesNameForAnAddressThatWouldNotBeTried() {
        final var found = twentyAddresses();
        found[19] = InetAddress.ofLiteral("10.0.0.1");
        final var guard = new AddressGuard(host -> found, List.of());

        final var refused = assertThrows(RefusedAddressException.class, () -> guard.resolve("up.test"));

        assertEquals("up.test: 10.0.0.1 is not a public address", refused.getMessage());
    }

    @Test
    void passesPublicAndPermittedAddresses() throws IOException {
        final var found = addresses("93.184.215.14", "127.0.0.1", "::1");

        assertArrayEquals(found, new AddressGuard(host -> found, TestUpstream.loopback()).resolve("up.test"));
    }

    @Test
    void refusesOnePrivateAddressAmongPublicOnes() {
        final var guard = new AddressGuard(host -> addresses("93.184.215.14", "10.0.0.1"), TestUpstream.loopback());

        assertThrows(RefusedAddressException.class, () -> guard.resolve("up.test"));
    }
}
