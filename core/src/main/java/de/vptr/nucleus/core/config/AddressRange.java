package de.vptr.nucleus.core.config;

import java.math.BigInteger;
import java.net.InetAddress;

/**
 * A block of IP addresses, such as 192.168.1.0/24: {@code first} is its first address, and {@code prefix} the number of
 * leading bits all its addresses share.
 */
public record AddressRange(InetAddress first, int prefix) {

    /** Refuses a prefix longer than the address, and a first address with bits set after the prefix. */
    public AddressRange {
        final var hostBits = first.getAddress().length * Byte.SIZE - prefix;
        if (prefix < 0 || hostBits < 0
                || new BigInteger(1, first.getAddress()).mod(BigInteger.ONE.shiftLeft(hostBits)).signum() != 0) {
            throw new IllegalArgumentException("not a prefix of the address");
        }
    }

    /** Reads a range in CIDR form, without ever asking DNS. */
    static AddressRange parse(final String text) {
        final var slash = text.indexOf('/');
        if (slash < 0) {
            throw new IllegalArgumentException("no prefix");
        }
        return new AddressRange(InetAddress.ofLiteral(text.substring(0, slash)),
                Integer.parseInt(text.substring(slash + 1)));
    }

    /** Whether the address is in this block. An IPv4 block holds no IPv6 address, and the other way round. */
    public boolean contains(final InetAddress address) {
        final var mine = this.first.getAddress();
        final var theirs = address.getAddress();
        return mine.length == theirs.length && new BigInteger(1, mine).xor(new BigInteger(1, theirs))
                .shiftRight(mine.length * Byte.SIZE - this.prefix).signum() == 0;
    }

    /** Whether the whole of the other block is in this one. */
    boolean contains(final AddressRange range) {
        return range.prefix >= this.prefix && this.contains(range.first);
    }
}
