package de.vptr.nucleus.app;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

import io.quarkus.test.common.http.TestHTTPResource;

/**
 * Requests to {@link LinkResource} over a raw socket, since the JDK's client refuses to set {@code Host}. The packaged
 * application does not have that resource.
 */
abstract class LinkRequests {

    static final String LINK = "https://npm.example.org/left-pad/-/left-pad-1.3.0.tgz";
    static final String ACCEPTED_HOST = "Host: npm.example.org";
    static final String FORGED_NAME = "evil.example.net";

    private static final int TIMEOUT_MILLIS = 10_000;

    @TestHTTPResource("link")
    URI endpoint;

    /**
     * Forwarding headers that could change a link, one by one, then together. X-Forwarded-Ssl is only sent alone, since
     * Quarkus answers a 400 where it contradicts the others.
     */
    static Stream<String> forgedHeaders() {
        final var headers =
                List.of("Forwarded: host=" + FORGED_NAME + ":8081;proto=http", "X-Forwarded-Host: " + FORGED_NAME,
                        "X-Forwarded-Proto: http", "X-Forwarded-Port: 8081", "X-Forwarded-Prefix: /" + FORGED_NAME);
        return Stream.concat(headers.stream(), Stream.of(String.join("\r\n", headers), "X-Forwarded-Ssl: on"));
    }

    /** The whole response: status line, headers and body, one character for each byte. */
    String get(final String... headers) throws IOException {
        return this.getTarget(this.endpoint.getPath(), headers);
    }

    /** As {@link #get}, for any request target, which is sent as it is written. */
    String getTarget(final String target, final String... headers) throws IOException {
        try (var socket = new Socket()) {
            socket.setSoTimeout(TIMEOUT_MILLIS);
            socket.connect(new InetSocketAddress(this.endpoint.getHost(), this.endpoint.getPort()), TIMEOUT_MILLIS);
            final var request =
                    "GET " + target + " HTTP/1.1\r\nConnection: close\r\n" + String.join("\r\n", headers) + "\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
