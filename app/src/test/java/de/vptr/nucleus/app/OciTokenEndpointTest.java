package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.OciEndpointTest.image;
import static de.vptr.nucleus.app.RepositoryUpstream.OCI;
import static de.vptr.nucleus.app.RepositoryUpstream.PASSWORD;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Base64;
import java.util.List;
import java.util.logging.Level;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.sun.net.httpserver.HttpExchange;

import de.vptr.nucleus.app.fill.LogCapture;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/** A registry that asks for a token, which its token service at another port gives. */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class OciTokenEndpointTest extends RepositoryTests {

    private static final String TYPE = "application/vnd.oci.image.index.v1+json";
    private static final byte[] MANIFEST = "{\"schemaVersion\":2}".getBytes(US_ASCII);
    private static final String TOKEN = "planted-token";
    private static final String REALM = "/planted-realm";
    private static final String SERVICE = "planted-service";
    private static final String GOOD = "{\"token\":\"" + TOKEN + "\"}";
    private static final String BASIC =
            "Basic " + Base64.getEncoder().encodeToString(("reader:" + PASSWORD).getBytes(US_ASCII));

    /** The registry answers 401 with this challenge, or with the usual one, unless the request has the token. */
    private void publish(final String path, final String challenge, final boolean takesTheToken) {
        this.upstream.answer("/oci-token/v2/" + path, exchange -> {
            if (takesTheToken && ("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                send(exchange, MANIFEST, TYPE);
            } else {
                exchange.getResponseHeaders().add("WWW-Authenticate", challenge);
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
            }
        });
    }

    private static void send(final HttpExchange exchange, final byte[] body, final String type) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private String challenge(final String realm) {
        return "Bearer realm=\"" + realm + "\",service=\"" + SERVICE + "\"";
    }

    @Test
    void pullsWithToken() throws IOException {
        final var path = image() + "/manifests/latest";
        this.publish(path, this.challenge(this.upstream.tokenService(REALM)), true);
        this.upstream.publish(REALM, GOOD.getBytes(US_ASCII));
        final var client = this.connect(OCI);
        client.request("GET", "/v2/token/" + path);

        final var response = client.response();
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertEquals(new String(MANIFEST, US_ASCII), response.body());
        assertEquals(List.of("/oci-token/v2/" + path, REALM, "/oci-token/v2/" + path), this.upstream.paths());
        assertEquals(List.of(BASIC, BASIC, "Bearer " + TOKEN),
                this.upstream.requests().stream().map(request -> request.headers().getFirst("Authorization")).toList());
    }

    /** Each step of the token flow fails once, and the log holds neither a secret nor what the challenge says. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            challenge | WARN No content
            realm     | WARN Security event
            down      | WARN No content
            refused   | WARN No content
            answer    | WARN Security event
            token     | WARN No content
            registry  | WARN No content
            """)
    void logsNoSecretOfPullThatFails(final String step, final String start) throws IOException, SQLException {
        final var path = image() + "/manifests/latest";
        final var realm = this.upstream.tokenService(REALM);
        this.publish(path, switch (step) {
            case "challenge" -> this.challenge(realm) + ",realm=\"" + realm + "\"";
            case "realm" -> this.challenge("https://elsewhere.example" + REALM);
            default -> this.challenge(realm);
        }, !"registry".equals(step));
        switch (step) {
            case "down" -> this.upstream.refuse(REALM, 503);
            case "refused" -> this.upstream.refuse(REALM, 401);
            case "answer" -> this.upstream.publish(REALM, ("{\"token\":\"" + TOKEN).getBytes(US_ASCII));
            case "token" -> this.upstream.publish(REALM, ("{\"token\":\"" + TOKEN + " x\"}").getBytes(US_ASCII));
            default -> this.upstream.publish(REALM, GOOD.getBytes(US_ASCII));
        }
        try (var all = new LogCapture(Level.ALL)) {
            final var client = this.connect(OCI);
            client.request("GET", "/v2/token/" + path);
            assertEquals("HTTP/1.1 502 Bad Gateway", client.response().status());
            this.awaitLine(start);

            for (final var line : all.entries()) {
                for (final var secret : List.of(PASSWORD, BASIC.substring("Basic ".length()), TOKEN, REALM, SERVICE)) {
                    assertFalse(line.contains(secret), line);
                }
            }
        }
        assertEquals(0, this.entries());
    }
}
