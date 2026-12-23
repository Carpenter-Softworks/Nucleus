package de.vptr.nucleus.app.fill;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Clients that ask for one path at the same time. */
final class Crowd implements Closeable {

    private final List<WireClient> clients = new ArrayList<>();

    Crowd(final int port, final int size, final String path) throws IOException {
        for (var i = 0; i < size; i++) {
            final var client = new WireClient(port);
            this.clients.add(client);
            client.get(path);
        }
    }

    /** Receives the head of each response. */
    void heads() throws IOException {
        for (final var client : this.clients) {
            client.head();
        }
    }

    /** Checks that each client gets the whole content. {@link #heads} must not have been called. */
    void assertComplete(final byte[] content) throws IOException {
        for (final var client : this.clients) {
            client.response().assertComplete(content);
        }
    }

    /** Closes every connection, as clients that give up do. */
    void leave() throws IOException {
        this.close();
    }

    @Override
    public void close() throws IOException {
        for (final var client : this.clients) {
            client.close();
        }
    }
}
