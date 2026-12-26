import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * The scripted HTTPS upstream of the proxy checks. It writes its responses itself, since the checks need exact control
 * over how a response ends. Arguments: port, certificate (PEM), private key (PEM, PKCS#8, unencrypted), request log.
 * <p>
 * It serves {@code /repo/check/<kind>-<tag>/1/<kind>-<tag>-1.jar|pom} with a correct {@code .sha1}. What the kind does
 * to the artifact: {@code good} sends 1 MiB at once; {@code wrong} the same with a last byte that differs from what the
 * {@code .sha1} says; {@code short} declares 1 MiB and closes after half; {@code slow} sends 8 MiB, 64 KiB every 0.5 s;
 * {@code nolength} 1 MiB chunked, 64 KiB every 5 s.
 */
public final class Upstream {

    private static final int MIB = 1024 * 1024;
    private static final int CHUNK = 64 * 1024;
    private static final Pattern PATH = Pattern.compile("/repo/check/"
            + "(?<name>(?<kind>good|wrong|short|slow|nolength)-[A-Za-z0-9]+(?:-[A-Za-z0-9]+)?)"
            + "/1/\\k<name>-1\\.(?<ext>jar|pom)(?<sum>\\.sha1)?");
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private enum Kind {
        GOOD(MIB, 0),
        WRONG(MIB, 0),
        SHORT(MIB, 0),
        SLOW(8 * MIB, 500),
        NOLENGTH(MIB, 5000);

        private final int size;
        /** Milliseconds of silence before each 64 KiB. */
        private final long delay;

        Kind(final int size, final long delay) {
            this.size = size;
            this.delay = delay;
        }
    }

    /** One request and what was sent for it, which is what the log line says. */
    private static final class Exchange {

        private final OutputStream out;
        private int status;
        /** Bytes of the body, without the framing of chunks. */
        private long sent;
        private String end = "complete";

        private Exchange(final OutputStream out) {
            this.out = out;
        }

        private void head(final int code, final String... fields) throws IOException {
            this.status = code;
            final var head = new StringBuilder("HTTP/1.1 ").append(code).append(code == 200 ? " OK" : " Not Found")
                    .append("\r\nConnection: close\r\n");
            for (final var field : fields) {
                head.append(field).append("\r\n");
            }
            this.write(head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        }

        private void send(final byte[] data, final int from, final int length) throws IOException {
            this.out.write(data, from, length);
            this.out.flush();
            this.sent += length;
        }

        private void sendChunk(final byte[] data, final int from, final int length) throws IOException {
            final var chunk = new ByteArrayOutputStream(length + 16);
            chunk.writeBytes((Integer.toHexString(length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            chunk.write(data, from, length);
            chunk.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
            this.write(chunk.toByteArray());
            this.sent += length;
        }

        private void write(final byte[] data) throws IOException {
            this.out.write(data);
            this.out.flush();
        }
    }

    private final Path log;

    private Upstream(final Path log) {
        this.log = log;
    }

    public static void main(final String[] args) throws IOException, GeneralSecurityException {
        final var port = Integer.parseInt(args[0]);
        final var upstream = new Upstream(Path.of(args[3]));
        final var factory = context(Path.of(args[1]), Path.of(args[2])).getServerSocketFactory();
        try (var server = factory.createServerSocket(port)) {
            System.out.println("listening on " + port);
            System.out.flush();
            while (true) {
                final var socket = server.accept();
                // The handshake happens at the first read, in the connection's thread.
                Thread.ofVirtual().start(() -> upstream.connection(socket));
            }
        }
    }

    /** A TLS context around the certificate and the key, in a key store that exists in memory only. */
    private static SSLContext context(final Path certificate, final Path key)
            throws IOException, GeneralSecurityException {
        final var pem = Files.readString(key).replaceAll("-----[A-Z ]+-----|\\s", "");
        final var privateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        final var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        try (var in = Files.newInputStream(certificate)) {
            final var chain = CertificateFactory.getInstance("X.509").generateCertificate(in);
            store.setKeyEntry("upstream", privateKey, new char[0], new Certificate[] {chain});
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, new char[0]);
        final var context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }

    /** Answers one request and closes the connection, with a close_notify. A request body is never read. */
    private void connection(final Socket socket) {
        try (socket) {
            socket.setSoTimeout(30_000);
            final var in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            final var line = in.readLine();
            if (line == null) {
                return;
            }
            var range = "-";
            for (var header = in.readLine(); header != null && !header.isEmpty(); header = in.readLine()) {
                if (header.toLowerCase(Locale.ROOT).startsWith("range:")) {
                    range = header.substring("range:".length()).strip();
                }
            }
            final var request = line.split(" ");
            if (request.length != 3) {
                return;
            }
            final var exchange = new Exchange(socket.getOutputStream());
            try {
                serve(exchange, request[0], request[1]);
            } catch (final IOException e) {
                exchange.end = "client-closed";
            } finally {
                this.log(String.join(" ", TIME.format(Instant.now()), request[0], request[1], range,
                        Integer.toString(exchange.status), Long.toString(exchange.sent), exchange.end));
            }
        } catch (final IOException e) {
            System.out.println("connection ended: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.out.flush();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void serve(final Exchange exchange, final String method, final String path)
            throws IOException, InterruptedException {
        final var get = "GET".equals(method);
        final var match = PATH.matcher(path);
        if (!match.matches() || !get && !"HEAD".equals(method)) {
            exchange.head(404, "Content-Length: 0");
            return;
        }
        final var kind = Kind.valueOf(match.group("kind").toUpperCase(Locale.ROOT));
        final var ext = match.group("ext");
        final var checksum = match.group("sum") != null;
        final var data = content(checksum ? path.substring(0, path.length() - ".sha1".length()) : path, kind.size, ext);
        if (checksum) {
            final var text = (HexFormat.of().formatHex(digest("SHA-1").digest(data)) + "\n")
                    .getBytes(StandardCharsets.ISO_8859_1);
            exchange.head(200, "Content-Type: text/plain", "Content-Length: " + text.length);
            if (get) {
                exchange.send(text, 0, text.length);
            }
            return;
        }
        final var chunked = kind == Kind.NOLENGTH;
        exchange.head(200, "Content-Type: " + ("jar".equals(ext) ? "application/java-archive" : "text/xml"),
                chunked ? "Transfer-Encoding: chunked" : "Content-Length: " + kind.size);
        if (!get) {
            return;
        }
        if (kind == Kind.WRONG) {
            data[data.length - 1] ^= 1;
        }
        final var stop = kind == Kind.SHORT ? kind.size / 2 : kind.size;
        for (var start = 0; start < stop; start += CHUNK) {
            Thread.sleep(kind.delay);
            final var length = Math.min(CHUNK, stop - start);
            if (chunked) {
                exchange.sendChunk(data, start, length);
            } else {
                exchange.send(data, start, length);
            }
        }
        if (chunked) {
            exchange.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        if (kind == Kind.SHORT) {
            // Closing the socket sends a close_notify, so that only the length is wrong. Without it, curl reports 56
            // (unexpected EOF in TLS) instead of 18 (transfer closed early).
            exchange.end = "cut-by-plan";
        }
    }

    /** The correct bytes of an artifact, which depend on its path only. */
    private static byte[] content(final String path, final int size, final String ext) {
        final var jar = "jar".equals(ext);
        final var digest = digest("SHA-256");
        final var out = new ByteArrayOutputStream(size + 128);
        for (var i = 0; out.size() < size; i++) {
            out.writeBytes(jar
                    ? digest.digest((path + ":" + i).getBytes(StandardCharsets.UTF_8))
                    : String.format(Locale.ROOT, "<!-- line %08d of %s -->\n", i, path)
                            .getBytes(StandardCharsets.UTF_8));
        }
        return Arrays.copyOf(out.toByteArray(), size);
    }

    private static MessageDigest digest(final String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private synchronized void log(final String line) throws IOException {
        Files.writeString(this.log, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
