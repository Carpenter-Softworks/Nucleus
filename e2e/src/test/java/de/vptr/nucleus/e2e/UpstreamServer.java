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
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLServerSocketFactory;

/**
 * The upstream's main class, which runs in a container that has nothing but the JDK. It serves the files of a directory
 * over TLS, with the key of the {@code javax.net.ssl.keyStore} properties, one request for each connection. It appends
 * the {@code Host} and the path of every request to a record.
 *
 * <p>
 * A path that names a directory gets the file {@link #INDEX} in it, as a package registry answers a name that also has
 * paths below it. An escaped slash counts as a slash, which is how a registry is asked for {@code @scope%2fname}.
 */
final class UpstreamServer {

    static final int PORT = 8443;

    /** How the name of a file starts that {@link Behaviour#SPOILED} answers with a wrong byte. */
    static final String SPOILED_PREFIX = "spoiled";

    /** What a directory is answered with. */
    static final String INDEX = "index.json";

    /**
     * nucleus verifies a file up to this size before it answers, so a smaller one gets no wrong byte and is not cut
     * off.
     */
    private static final int VERIFIED_FIRST = 64 * 1024;

    private final Path files;
    private final Path record;
    /** The paths that {@link Behaviour#INTERRUPTED} or {@link Behaviour#UNAVAILABLE} has answered before. */
    private final Set<String> answered = ConcurrentHashMap.newKeySet();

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
        final var behaviour = Behaviour.valueOf(path.substring(1, slash).toUpperCase(Locale.ROOT));
        final var name = path.substring(slash + 1);
        var file = this.files.resolve(name.replace("%2f", "/"));
        if (Files.isDirectory(file)) {
            file = file.resolve(INDEX);
        }
        if (behaviour == Behaviour.UNAVAILABLE && !this.answered.add(path)) {
            head(out, "503 Service Unavailable", 0);
        } else if (behaviour == Behaviour.MOVED) {
            head(out, "302 Found\r\nLocation: https://files:" + PORT + "/" + Behaviour.PLAIN.segment() + "/" + name, 0);
        } else if (Files.isRegularFile(file)) {
            final var content = Files.readAllBytes(file);
            head(out, "200 OK", content.length);
            final var spoiled =
                    behaviour == Behaviour.SPOILED && file.getFileName().toString().startsWith(SPOILED_PREFIX)
                            ? Behaviour.CORRUPT : behaviour;
            this.body(content.length > VERIFIED_FIRST ? spoiled : Behaviour.PLAIN, path, content, out);
        } else {
            head(out, "404 Not Found", 0);
        }
        out.flush();
    }

    private void body(final Behaviour behaviour, final String path, final byte[] content, final OutputStream out)
            throws IOException {
        if (behaviour == Behaviour.TRUNCATED || (behaviour == Behaviour.INTERRUPTED && this.answered.add(path))) {
            half(content, out);
            return;
        }
        if (behaviour == Behaviour.CORRUPT) {
            content[content.length - 1] ^= 1;
            half(content, out);
            out.write(content, content.length / 2, content.length - content.length / 2);
            return;
        }
        out.write(content);
    }

    /**
     * Sends the first half, then pauses, so that nucleus has most likely begun its answer before the rest, or the end,
     * shows that the content is bad.
     */
    private static void half(final byte[] content, final OutputStream out) throws IOException {
        out.write(content, 0, content.length / 2);
        out.flush();
        try {
            Thread.sleep(Duration.ofSeconds(1));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The status can be followed by further header lines. */
    private static void head(final OutputStream out, final String status, final int length) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Length: " + length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
    }
}
