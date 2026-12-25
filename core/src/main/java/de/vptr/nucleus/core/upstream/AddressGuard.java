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

    private final Lookup lookup;
    private final List<AddressRange> permitted;

    AddressGuard(final Lookup lookup, final List<AddressRange> permitted) {
        this.lookup = lookup;
        this.permitted = List.copyOf(permitted);
    }

    /**
     * The addresses of the name, if none of them is refused.
     *
     * @throws UnknownHostException
     *             also for a refused name, then with a {@link FetchDeniedException} as its cause, since this method may
     *             throw nothing else
     */
    @Override
    public InetAddress[] resolve(final String host) throws UnknownHostException {
        // The client passes on the Unicode form of an "xn--" name, which DNS does not know.
        final var name = IDN.toASCII(host);
        final var addresses = this.lookup.lookup(name);
        if (Arrays.stream(addresses).anyMatch(this::isRefused)) {
            final var refused = new UnknownHostException(name);
            refused.initCause(new FetchDeniedException(name + ": an address that is not public"));
            throw refused;
        }
        return addresses;
    }

    private boolean isRefused(final InetAddress address) {
        return NonPublicAddresses.include(address)
                && this.permitted.stream().noneMatch(range -> range.contains(address));
    }
}
