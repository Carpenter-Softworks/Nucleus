package de.vptr.nucleus.e2e;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import javax.net.ssl.SSLServerSocketFactory;

/**
 * The upstream's main class, which runs in a container that has nothing but the JDK. It serves the files of a directory
 * over TLS, with the key of the {@code javax.net.ssl.keyStore} properties, one request for each connection, on
 * {@link #PORT} and on 443. It appends the {@code Host} and the path of every request to a record.
 *
 * <p>
 * A path that names a directory gets the file {@link #INDEX} in it, as a package registry answers a name that also has
 * paths below it. An escaped slash counts as a slash, which is how a registry is asked for {@code @scope%2fname}. The
 * answer to a path that ends in a slash has the type of a Python index's JSON page: nucleus takes a project's page only
 * with it, and asks for one with such a path, as for no other file.
 *
 * <p>
 * A path that begins with {@code /v2/} has no {@link Behaviour}: there it stands in for a registry that a client asks
 * directly, past nucleus. {@code /token} is the token service of {@link Behaviour#CHALLENGED}.
 */
final class UpstreamServer {

    static final int PORT = 8443;

    /** How the name of a file starts that {@link Behaviour#SPOILED} answers with a wrong byte. */
    static final String SPOILED_PREFIX = "spoiled";

    /** The user name of the login that the token service takes. */
    static final String USER = "e2e-upstream";

    /** What the name of a file ends with that releases the one before it, see {@link Behaviour#HELD}. */
    static final String RELEASED = ".released";

    /** The port of a registry that a client asks without one, as Docker Hub. */
    private static final int HTTPS_PORT = 443;

    private static final Pattern IMAGE_FILE = Pattern.compile("v2/(?<name>.+)/(manifests|blobs)/[^/]+");

    private static final Pattern MEDIA_TYPE = Pattern.compile("\"mediaType\"\\s*:\\s*\"(?<type>[^\"]+)\"");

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

    /** The tokens of this run by their scope. */
    private final Map<String, String> tokens = new ConcurrentHashMap<>();
    private final String login;

    private UpstreamServer(final Path files, final Path record, final String password) {
        this.files = files;
        this.record = record;
        this.login = "Basic "
                + Base64.getEncoder().encodeToString((USER + ":" + password).getBytes(StandardCharsets.US_ASCII));
    }

    /** Takes the directory of the files, the file of the record and the password of the token service's login. */
    public static void main(final String[] arguments) throws IOException {
        final var server = new UpstreamServer(Path.of(arguments[0]), Path.of(arguments[1]), arguments[2]);
        final var factory = SSLServerSocketFactory.getDefault();
        // Both are bound before either accepts, so that PORT, which the start waits for, stands for both.
        try (var unnamed = factory.createServerSocket(HTTPS_PORT); var socket = factory.createServerSocket(PORT)) {
            Thread.ofVirtual().start(() -> server.accept(unnamed));
            server.accept(socket);
        }
    }

    private void accept(final ServerSocket socket) {
        try {
            while (true) {
                final var connection = socket.accept();
                Thread.ofVirtual().start(() -> this.serve(connection));
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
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
            var authorization = "";
            for (var line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("host:")) {
                    host = line.substring("host:".length()).strip();
                } else if (line.toLowerCase(Locale.ROOT).startsWith("authorization:")) {
                    authorization = line.substring("authorization:".length()).strip();
                }
            }
            final var words = request.split(" ", -1);
            final var path = words[1];
            this.record(host + " " + path);
            this.answer("HEAD".equals(words[0]), path, authorization, connection.getOutputStream());
            // A close alone sends a user_canceled alert first under TLS 1.3, and apt 3.0.4 then fails a short download.
            connection.shutdownOutput();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private synchronized void record(final String line) throws IOException {
        Files.writeString(this.record, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * Answers the token service's path, a path of the form {@code /v2/<file>} or one of the form
     * {@code /<behaviour>/<file>}. A HEAD gets the headers alone.
     */
    private void answer(final boolean headOnly, final String path, final String authorization, final OutputStream out)
            throws IOException {
        if (path.startsWith("/token?")) {
            this.token(headOnly, path.substring(path.indexOf('?') + 1), authorization, out);
        } else if ("/v2/".equals(path)) {
            text(headOnly, "{}", out);
        } else if (path.startsWith("/v2/")) {
            this.file(headOnly, Behaviour.PLAIN, true, path, path.substring(1), out);
        } else {
            final var slash = path.indexOf('/', 1);
            final var behaviour = Arrays.stream(Behaviour.values())
                    .filter(one -> slash > 0 && one.segment().equals(path.substring(1, slash))).findFirst();
            if (behaviour.isEmpty()) {
                head(out, "404 Not Found", 0);
            } else {
                this.answer(headOnly, behaviour.get(), path, path.substring(slash + 1), authorization, out);
            }
        }
        out.flush();
    }

    /** Answers a path whose first segment names the behaviour, and the rest the file. */
    private void answer(final boolean headOnly, final Behaviour behaviour, final String path, final String name,
            final String authorization, final OutputStream out) throws IOException {
        if (behaviour == Behaviour.UNAVAILABLE && !this.answered.add(path)) {
            head(out, "503 Service Unavailable", 0);
        } else if (behaviour == Behaviour.MOVED) {
            head(out, "302 Found\r\nLocation: https://files:" + PORT + "/" + Behaviour.PLAIN.segment() + "/" + name, 0);
        } else if (behaviour == Behaviour.CHALLENGED && !this.admits(authorization, name)) {
            head(out, "401 Unauthorized\r\nWWW-Authenticate: Bearer realm=\"https://tokens:" + PORT
                    + "/token\",service=\"upstream\"", 0);
        } else {
            this.file(headOnly, behaviour, false, path, name, out);
        }
    }

    /** Returns whether the request has the token that was made for the image of this file. */
    private boolean admits(final String authorization, final String name) {
        final var image = IMAGE_FILE.matcher(name);
        if (!image.matches()) {
            return false;
        }
        final var token = this.tokens.get("repository:" + image.group("name") + ":pull");
        return token != null && authorization.equals("Bearer " + token);
    }

    private void token(final boolean headOnly, final String query, final String authorization, final OutputStream out)
            throws IOException {
        if (!authorization.equals(this.login)) {
            head(out, "401 Unauthorized", 0);
            return;
        }
        final var scope = Arrays.stream(query.split("&")).filter(one -> one.startsWith("scope="))
                .map(one -> URLDecoder.decode(one.substring("scope=".length()), StandardCharsets.UTF_8)).findFirst()
                .orElse("");
        final var token = this.tokens.computeIfAbsent(scope, _ -> UUID.randomUUID().toString());
        text(headOnly, "{\"token\":\"" + token + "\",\"expires_in\":300}", out);
    }

    /** A manifest has its media type, and for a client that asks directly also its digest, as a registry sends them. */
    private void file(final boolean headOnly, final Behaviour behaviour, final boolean direct, final String path,
            final String name, final OutputStream out) throws IOException {
        var file = this.files.resolve(name.replace("%2f", "/"));
        if (Files.isDirectory(file)) {
            file = file.resolve(INDEX);
        }
        if (!Files.isRegularFile(file)) {
            head(out, "404 Not Found", 0);
            return;
        }
        final var content = Files.readAllBytes(file);
        var status = "200 OK";
        if (path.contains("/manifests/")) {
            final var type = MEDIA_TYPE.matcher(new String(content, StandardCharsets.ISO_8859_1));
            if (type.find()) {
                status += "\r\nContent-Type: " + type.group("type");
            }
            if (direct) {
                status += "\r\nDocker-Content-Digest: sha256:" + Library.checksum("SHA-256", content);
            }
        } else if (path.endsWith("/")) {
            status += "\r\nContent-Type: application/vnd.pypi.simple.v1+json";
        }
        final var sent = of(behaviour, file, content);
        head(out, status, content.length + (sent == Behaviour.SWITCHED ? VERIFIED_FIRST : 0));
        if (!headOnly) {
            this.body(sent, path, file, content, out);
        }
    }

    /**
     * Returns how this file is sent: a small one as it is, and {@link Behaviour#SPOILED} and {@link Behaviour#SWITCHED}
     * are about its name and its first byte.
     */
    private static Behaviour of(final Behaviour behaviour, final Path file, final byte[] content) {
        if (content.length <= VERIFIED_FIRST) {
            return Behaviour.PLAIN;
        }
        if (behaviour == Behaviour.SWITCHED) {
            return content[0] == '{' ? behaviour : Behaviour.PLAIN;
        }
        if (behaviour != Behaviour.SPOILED) {
            return behaviour;
        }
        return file.getFileName().toString().startsWith(SPOILED_PREFIX) ? Behaviour.CORRUPT : Behaviour.PLAIN;
    }

    private static void text(final boolean headOnly, final String body, final OutputStream out) throws IOException {
        final var content = body.getBytes(StandardCharsets.US_ASCII);
        head(out, "200 OK\r\nContent-Type: application/json", content.length);
        if (!headOnly) {
            out.write(content);
        }
    }

    private void body(final Behaviour behaviour, final String path, final Path file, final byte[] content,
            final OutputStream out) throws IOException {
        if (behaviour == Behaviour.HELD) {
            out.write(content, 0, content.length / 2);
            out.flush();
            await(file.resolveSibling(file.getFileName() + RELEASED));
            out.write(content, content.length / 2, content.length - content.length / 2);
            return;
        }
        if (behaviour == Behaviour.TRUNCATED || ((behaviour == Behaviour.INTERRUPTED || behaviour == Behaviour.SWITCHED)
                && this.answered.add(path))) {
            half(content, out);
            return;
        }
        if (behaviour == Behaviour.SWITCHED) {
            content[0] = 'x';
            out.write(content);
            out.flush();
            sleep(Duration.ofSeconds(1));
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
        sleep(Duration.ofSeconds(1));
    }

    /** Waits until the file exists, at most a minute. */
    private static void await(final Path file) {
        final var deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos();
        while (!Files.exists(file) && System.nanoTime() < deadline) {
            sleep(Duration.ofMillis(100));
        }
    }

    private static void sleep(final Duration time) {
        try {
            Thread.sleep(time);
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
