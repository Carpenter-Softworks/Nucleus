package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
class AddressGuardTest {

    private static InetAddress[] addresses(final String... literals) {
        return List.of(literals).stream().map(InetAddress::ofLiteral).toArray(InetAddress[]::new);
    }

    @Test
    void passesPublicAndPermittedAddresses() throws IOException {
        final var found = addresses("93.184.215.14", "127.0.0.1", "::1");

        assertArrayEquals(found, new AddressGuard(host -> found, TestUpstream.loopback()).resolve("up.test"));
    }

    @Test
    void refusesOnePrivateAddressAmongPublicOnes() {
        final var guard = new AddressGuard(host -> addresses("93.184.215.14", "10.0.0.1"), TestUpstream.loopback());

        final var refused = assertThrows(UnknownHostException.class, () -> guard.resolve("up.test"));

        assertInstanceOf(FetchDeniedException.class, refused.getCause());
    }

    @Test
    void refusesNameWithOneRefusedAddress() throws IOException, GeneralSecurityException {
        try (var server = TestUpstream.answering(TestUpstream.ok("content"));
                var client = new UpstreamClient(TestUpstream.upstream(server.url()), (host, cause) -> {
                }, host -> addresses("127.0.0.1", "10.0.0.1"), Duration.ofSeconds(10), Duration.ofSeconds(10))) {
            final var denied = assertThrows(FetchDeniedException.class, () -> client.get(server.url(), "*/*", 100));

            assertEquals("up.test: an address that is not public", denied.getMessage());
            assertEquals(0, server.connections());
        }
    }
}
