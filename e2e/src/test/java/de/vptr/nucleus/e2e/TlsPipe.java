package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;

import javax.net.ssl.SSLServerSocketFactory;

/**
 * The main class of the TLS end in front of nucleus, which runs in a container that has nothing but the JDK. For every
 * connection that it accepts, with the key of the {@code javax.net.ssl.keyStore} properties, it opens a plain one to
 * nucleus and copies the bytes in both directions without reading them.
 *
 * <p>
 * The first direction that ends or breaks ends both connections. So a response that nucleus cuts off reaches the client
 * cut off.
 */
final class TlsPipe {

    static final int PORT = 8443;

    private TlsPipe() {
    }

    /** Takes the host and the port of nucleus. */
    public static void main(final String[] arguments) throws IOException {
        final var host = arguments[0];
        final var port = Integer.parseInt(arguments[1]);
        try (var server = SSLServerSocketFactory.getDefault().createServerSocket(PORT)) {
            while (true) {
                final var client = server.accept();
                Thread.ofVirtual().start(() -> serve(client, host, port));
            }
        }
    }

    private static void serve(final Socket client, final String host, final int port) {
        try (client; var nucleus = new Socket(host, port)) {
            Thread.ofVirtual().start(() -> copy(client, nucleus));
            copy(nucleus, client);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Copies until one of the two ends, then closes both, which also ends the copy of the other direction. That one,
     * and a connection that a peer broke, end their thread with the exception.
     */
    private static void copy(final Socket from, final Socket to) {
        try (from; to) {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
