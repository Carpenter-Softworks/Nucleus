package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;

/** The links hold even where Quarkus is told to believe forwarding headers from everyone. */
@QuarkusTest
@TestProfile(ForwardingEnabledTest.ForwardingOptions.class)
class ForwardingEnabledTest extends LinkRequests {

    @ParameterizedTest
    @MethodSource("forgedHeaders")
    void answersWithConfiguredLinkOrRefuses(final String forged) throws IOException {
        final var response = this.get(ACCEPTED_HOST, forged);
        assertTrue(response.endsWith("\r\n\r\n" + LINK) || response.startsWith("HTTP/1.1 421 "), response);
        assertFalse(response.contains(FORGED_NAME), response);
    }

    /** Quarkus rewrites {@code Host} from the forwarded one, which shows that the options above took effect. */
    @Test
    void refusesForwardedHost() throws IOException {
        final var response = this.get(ACCEPTED_HOST, "X-Forwarded-Host: " + FORGED_NAME);
        assertTrue(response.startsWith("HTTP/1.1 421 "), response);
    }

    @Test
    void answersTrustedProxyWithCorrectHeaders() throws IOException {
        final var response = this.get(ACCEPTED_HOST, "X-Forwarded-Host: npm.example.org", "X-Forwarded-Proto: https",
                "X-Forwarded-Port: 443");
        assertTrue(response.startsWith("HTTP/1.1 200 ") && response.endsWith("\r\n\r\n" + LINK), response);
    }

    /** Every option that believes a forwarding header, from every peer. */
    @SuppressWarnings("PMD.PublicMemberInNonPublicType") // Quarkus needs its public constructor
    public static class ForwardingOptions implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            final var options = Stream
                    .of("proxy-address-forwarding", "allow-forwarded", "allow-x-forwarded", "enable-forwarded-host",
                            "enable-forwarded-prefix", "enable-trusted-proxy-header")
                    .collect(Collectors.toMap("quarkus.http.proxy."::concat, _ -> "true"));
            options.put("quarkus.http.proxy.trusted-proxies", "0.0.0.0/0,::/0");
            return options;
        }
    }
}
