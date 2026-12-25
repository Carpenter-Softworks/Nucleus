package de.vptr.nucleus.core.upstream;

import java.net.IDN;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;

import org.apache.hc.client5.http.SystemDefaultDnsResolver;

import de.vptr.nucleus.core.config.AddressRange;
import de.vptr.nucleus.core.config.NonPublicAddresses;

/**
 * The client's resolver. It connects only to what this returns, so the addresses that were checked are the ones it
 * uses. One address that is not public refuses the whole name, unless the upstream permits it.
 */
final class AddressGuard extends SystemDefaultDnsResolver {

    /** The client tries each in turn, which has to end some time. Java puts IPv4 first, so IPv6 needs its room. */
    private static final int MAX_ADDRESSES = 16;

    private final Lookup lookup;
    private final List<AddressRange> permitted;

    AddressGuard(final Lookup lookup, final List<AddressRange> permitted) {
        this.lookup = lookup;
        this.permitted = List.copyOf(permitted);
    }

    /**
     * The first addresses of the name, if none of all its addresses is refused.
     *
     * @throws RefusedAddressException
     *             if one is
     * @throws UnknownHostException
     *             if the name has none
     */
    @Override
    public InetAddress[] resolve(final String host) throws UnknownHostException {
        // The client passes on the Unicode form of an "xn--" name, which DNS does not know.
        final var name = IDN.toASCII(host);
        final var addresses = this.lookup.lookup(name);
        final var refused = Arrays.stream(addresses).filter(this::isRefused).findFirst();
        if (refused.isPresent()) {
            throw new RefusedAddressException(
                    name + ": " + refused.get().getHostAddress() + " is not a public address");
        }
        return Arrays.copyOf(addresses, Math.min(addresses.length, MAX_ADDRESSES));
    }

    private boolean isRefused(final InetAddress address) {
        return NonPublicAddresses.include(address)
                && this.permitted.stream().noneMatch(range -> range.contains(address));
    }
}
