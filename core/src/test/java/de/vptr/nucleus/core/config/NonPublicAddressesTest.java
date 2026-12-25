package de.vptr.nucleus.core.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NonPublicAddressesTest {

    /** Each range's first and last address, and the public neighbours it has, or nothing. */
    private static final String TABLE = """
            0.0.0.0, 0.255.255.255, '', 1.0.0.0
            10.0.0.0, 10.255.255.255, 9.255.255.255, 11.0.0.0
            100.64.0.0, 100.127.255.255, 100.63.255.255, 100.128.0.0
            127.0.0.0, 127.255.255.255, 126.255.255.255, 128.0.0.0
            169.254.0.0, 169.254.255.255, 169.253.255.255, 169.255.0.0
            172.16.0.0, 172.31.255.255, 172.15.255.255, 172.32.0.0
            192.0.0.0, 192.0.0.255, 191.255.255.255, 192.0.1.0
            192.0.2.0, 192.0.2.255, 192.0.1.255, 192.0.3.0
            192.88.99.0, 192.88.99.255, 192.88.98.255, 192.88.100.0
            192.168.0.0, 192.168.255.255, 192.167.255.255, 192.169.0.0
            198.18.0.0, 198.19.255.255, 198.17.255.255, 198.20.0.0
            198.51.100.0, 198.51.100.255, 198.51.99.255, 198.51.101.0
            203.0.113.0, 203.0.113.255, 203.0.112.255, 203.0.114.0
            224.0.0.0, 239.255.255.255, 223.255.255.255, ''
            240.0.0.0, 255.255.255.255, '', ''
            168.63.129.16, 168.63.129.16, 168.63.129.15, 168.63.129.17
            ::, 1fff:ffff:ffff:ffff:ffff:ffff:ffff:ffff, '', 2000::
            4000::, 7fff:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 3fff:ffff:ffff:ffff:ffff:ffff:ffff:ffff, ''
            8000::, ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff, '', ''
            2001::, 2001:1ff:ffff:ffff:ffff:ffff:ffff:ffff, 2000:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2001:200::
            2001:db8::, 2001:db8:ffff:ffff:ffff:ffff:ffff:ffff, 2001:db7:ffff:ffff:ffff:ffff:ffff:ffff, 2001:db9::
            2002::, 2002:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2001:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2003::
            3fff::, 3fff:fff:ffff:ffff:ffff:ffff:ffff:ffff, 3ffe:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 3fff:1000::
            """;

    @ParameterizedTest
    @CsvSource(textBlock = TABLE)
    void includesFirstAndLastOfEachRange(final String first, final String last) {
        assertTrue(NonPublicAddresses.include(InetAddress.ofLiteral(first)));
        assertTrue(NonPublicAddresses.include(InetAddress.ofLiteral(last)));
    }

    @ParameterizedTest
    @CsvSource(textBlock = TABLE)
    void leavesTheNeighboursPublic(final String first, final String last, final String before, final String after) {
        Stream.of(before, after).filter(address -> !address.isEmpty())
                .forEach(address -> assertFalse(NonPublicAddresses.include(InetAddress.ofLiteral(address)), address));
    }

    @Test
    void includesMappedLoopback() throws UnknownHostException {
        final var bytes = new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1 };
        final var mapped = Inet6Address.getByAddress(null, bytes, -1);
        assertInstanceOf(Inet6Address.class, mapped);
        assertTrue(NonPublicAddresses.include(mapped));
    }
}
