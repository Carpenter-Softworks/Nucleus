package de.vptr.nucleus.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
class AddressRangeTest {

    @ParameterizedTest
    @CsvSource({ "192.168.1.0/24, 192.168.1.0, true", "192.168.1.0/24, 192.168.1.255, true",
            "192.168.1.0/24, 192.168.0.255, false", "192.168.1.0/24, 192.168.2.0, false", "10.0.0.1/32, 10.0.0.1, true",
            "10.0.0.1/32, 10.0.0.0, false", "0.0.0.0/0, 255.255.255.255, true", "fd00::/8, fdff::1, true",
            "fd00::/8, fe00::, false", "::/0, 10.0.0.1, false", "0.0.0.0/0, ::1, false" })
    void containsAddressesThatShareThePrefix(final String range, final String address, final boolean contained) {
        assertEquals(contained, AddressRange.parse(range).contains(InetAddress.ofLiteral(address)));
    }

    @ParameterizedTest
    @CsvSource({ "10.0.0.0/8, 10.0.0.0/8, true", "10.0.0.0/8, 10.1.0.0/16, true", "10.0.0.0/8, 10.0.0.0/7, false",
            "10.0.0.0/8, 11.0.0.0/16, false" })
    void containsBlocksInsideIt(final String outer, final String inner, final boolean contained) {
        assertEquals(contained, AddressRange.parse(outer).contains(AddressRange.parse(inner)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "10.0.0.0", "10.0.0.0/", "/8", "10.0.0.0/x", "10.0.0.0/8/8", "10.0.0.0/-1",
            "10.0.0.0/33", "::/129", "192.168.1.5/24", "fd00::1/8", "localhost/8" })
    void refusesWhatIsNoRange(final String text) {
        assertThrows(IllegalArgumentException.class, () -> AddressRange.parse(text));
    }

    @Test
    void readsBothFamilies() {
        assertEquals(new AddressRange(InetAddress.ofLiteral("10.0.0.0"), 8), AddressRange.parse("10.0.0.0/8"));
        assertEquals(new AddressRange(InetAddress.ofLiteral("::1"), 128), AddressRange.parse("::1/128"));
    }
}
