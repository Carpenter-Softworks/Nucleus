package de.vptr.nucleus.app.fill;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** A client on a plain socket, because an HTTP client hides what is on the wire. Every read has a timeout. */
public final class WireClient implements Closeable {

    private static final int TIMEOUT_MILLIS = 5000;

    private final Socket socket;
    private final String host;
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();

    public WireClient(final int port) throws IOException {
        this(port, "npm.example.org");
    }

    /** One whose requests name this host. */
    public WireClient(final int port, final String host) throws IOException {
        this.host = host;
        this.socket = new Socket(InetAddress.getLoopbackAddress(), port);
        this.socket.setSoTimeout(TIMEOUT_MILLIS);
    }

    /** Requests paths without waiting for a response. The requests travel together, so the server has all or none. */
    void get(final String... paths) throws IOException {
        this.write(Stream.of(paths).map(path -> message(this.host, "GET", path)).collect(Collectors.joining()));
    }

    /** Requests one path, with any method and further header fields, each as {@code name: value}. */
    public void request(final String method, final String path, final String... fields) throws IOException {
        this.requestOf(this.host, method, path, fields);
    }

    /** As {@link #request}, for another host. */
    public void requestOf(final String host, final String method, final String path, final String... fields)
            throws IOException {
        this.write(message(host, method, path, fields));
    }

    /** The host is that of a {@code publicUrl} in the test configuration, since {@code HostFilter} refuses others. */
    private static String message(final String host, final String method, final String path, final String... fields) {
        return "%s %s HTTP/1.1\r\nHost: %s\r\n%s\r\n".formatted(method, path, host,
                Stream.of(fields).map(field -> field + "\r\n").collect(Collectors.joining()));
    }

    private void write(final String requests) throws IOException {
        this.socket.getOutputStream().write(requests.getBytes(StandardCharsets.US_ASCII));
    }

    /** Receives the head of the next response and nothing after it, so it also works for one without a body. */
    public Capture head() throws IOException {
        this.received.reset();
        while (!this.capture().raw().endsWith(Capture.BLANK_LINE)) {
            final var next = this.socket.getInputStream().read();
            if (next < 0) {
                throw new EOFException("No response, only: " + this.capture());
            }
            this.received.write(next);
        }
        return this.capture();
    }

    /** Receives what follows the head, as much as it declares. */
    Capture rest() throws IOException {
        return this.receive(this.capture().contentLength());
    }

    /** Receives this many bytes more of what follows the head, fewer only if the server closes the connection. */
    public Capture receive(final int count) throws IOException {
        this.received.write(this.socket.getInputStream().readNBytes(count));
        return this.capture();
    }

    /** Receives the next response, as much as it declares. */
    public Capture response() throws IOException {
        this.head();
        return this.rest();
    }

    /** Receives what follows the head until the server closes the connection, and fails if it does not. */
    public Capture untilClosed() throws IOException {
        this.socket.getInputStream().transferTo(this.received);
        return this.capture();
    }

    private Capture capture() {
        return new Capture(this.received.toString(StandardCharsets.ISO_8859_1));
    }

    @Override
    public void close() throws IOException {
        this.socket.close();
    }
}
