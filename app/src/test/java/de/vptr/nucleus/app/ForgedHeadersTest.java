package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.quarkus.test.junit.QuarkusTest;

@QuarkusTest
class ForgedHeadersTest extends LinkRequests {

    private static final String REFUSAL = "The Host of this request matches no publicUrl in the nucleus configuration.";

    @ParameterizedTest
    @MethodSource("forgedHeaders")
    void forwardingHeadersChangeNothing(final String forged) throws IOException {
        final var clean = this.get(ACCEPTED_HOST);
        assertTrue(clean.startsWith("HTTP/1.1 200 ") && clean.endsWith("\r\n\r\n" + LINK), clean);
        assertEquals(clean, this.get(ACCEPTED_HOST, forged));
    }

    /** The JDK's client offers an upgrade to HTTP/2, where a request need not carry {@code Host}. */
    @Test
    void staysOnHttp11() throws IOException, InterruptedException {
        try (var client = HttpClient.newHttpClient()) {
            final var response = client.send(HttpRequest.newBuilder(this.endpoint).build(), BodyHandlers.discarding());
            assertEquals(Version.HTTP_1_1, response.version());
        }
    }

    @Test
    void refusesForgedHostAsMisdirected() throws IOException {
        final var response = this.get("Host: " + FORGED_NAME);
        assertTrue(response.startsWith("HTTP/1.1 421 "), response);
        assertTrue(response.contains("\r\nContent-Type: text/plain\r\n"), response);
        assertTrue(response.endsWith("\r\n\r\n" + REFUSAL), response);
        assertFalse(response.contains(FORGED_NAME), response);
    }

    @ParameterizedTest
    @ValueSource(strings = { "X-Forwarded-Host: npm.example.org", ACCEPTED_HOST + "\r\n" + ACCEPTED_HOST,
            ACCEPTED_HOST + "\r\nHost: " + FORGED_NAME, "Host: " + FORGED_NAME + "\r\n" + ACCEPTED_HOST })
    void refusesMissingAndRepeatedHost(final String headers) throws IOException {
        final var response = this.get(headers);
        assertTrue(response.matches("(?s)HTTP/1\\.1 4(00|21) .*"), response);
        assertFalse(response.contains(FORGED_NAME) || response.contains(LINK), response);
    }
}
