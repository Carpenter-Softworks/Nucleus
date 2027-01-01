package de.vptr.nucleus.core.config;

import java.net.InetAddress;
import java.util.List;
import java.util.stream.Stream;

/**
 * The addresses outside the public internet, which an upstream is reached at only if its {@code privateAddresses}
 * permit it. They cover every block that the IANA special-purpose registries list as not globally reachable (compared
 * on 2026-12-25).
 */
public final class NonPublicAddresses {

    private static final List<AddressRange> RANGES = Stream.of("0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10",
            "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24",
            "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
            // Azure's metadata address, in public space.
            "168.63.129.16/32",
            // Everything outside 2000::/3: loopback, unspecified, mapped, NAT64's reserved prefixes, unique local,
            // link-local, multicast.
            "::/3", "4000::/2", "8000::/1",
            // Special-purpose blocks inside 2000::/3.
            "2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20").map(AddressRange::parse).toList();

    private NonPublicAddresses() {
    }

    /** Whether the address is one of them. */
    public static boolean include(final InetAddress address) {
        return RANGES.stream().anyMatch(range -> range.contains(address));
    }

    /** Whether the whole block lies inside one of their ranges. */
    static boolean include(final AddressRange block) {
        return RANGES.stream().anyMatch(range -> range.contains(block));
    }
}
