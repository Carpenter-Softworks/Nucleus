package de.vptr.nucleus.e2e;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

import javax.net.ssl.SSLServerSocketFactory;

/**
 * The upstream's main class, which runs in a container that has nothing but the JDK. It serves the files of a directory
 * over TLS, with the key of the {@code javax.net.ssl.keyStore} properties, one request for each connection. It appends
 * the {@code Host} and the path of every request to a record.
 */
final class UpstreamServer {

    static final int PORT = 8443;

    private final Path files;
    private final Path record;

    private UpstreamServer(final Path files, final Path record) {
        this.files = files;
        this.record = record;
    }

    /** Takes the directory of the files and the file of the record. */
    public static void main(final String[] arguments) throws IOException {
        final var server = new UpstreamServer(Path.of(arguments[0]), Path.of(arguments[1]));
        try (var socket = SSLServerSocketFactory.getDefault().createServerSocket(PORT)) {
            while (true) {
                final var connection = socket.accept();
                Thread.ofVirtual().start(() -> server.serve(connection));
            }
        }
    }

    private void serve(final Socket connection) {
        try (connection;
                var in = new BufferedReader(
                        new InputStreamReader(connection.getInputStream(), StandardCharsets.ISO_8859_1))) {
            final var request = in.readLine();
            if (request == null) {
                return;
            }
            var host = "";
            for (var line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("host:")) {
                    host = line.substring("host:".length()).strip();
                }
            }
            final var path = request.split(" ", -1)[1];
            this.record(host + " " + path);
            this.answer(path, connection.getOutputStream());
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private synchronized void record(final String line) throws IOException {
        Files.writeString(this.record, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Answers a path of the form {@code /<behaviour>/<file>}. */
    private void answer(final String path, final OutputStream out) throws IOException {
        final var slash = path.indexOf('/', 1);
        final var file = this.files.resolve(path.substring(slash + 1));
        switch (Behaviour.valueOf(path.substring(1, slash).toUpperCase(Locale.ROOT))) {
            case PLAIN -> plain(file, out);
            default -> head(out, "404 Not Found", 0);
        }
        out.flush();
    }

    private static void plain(final Path file, final OutputStream out) throws IOException {
        if (Files.isRegularFile(file)) {
            final var content = Files.readAllBytes(file);
            head(out, "200 OK", content.length);
            out.write(content);
        } else {
            head(out, "404 Not Found", 0);
        }
    }

    private static void head(final OutputStream out, final String status, final int length) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Length: " + length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
    }
}
