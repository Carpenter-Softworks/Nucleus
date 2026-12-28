package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import de.vptr.nucleus.core.config.AddressRange;
import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;

/**
 * An HTTPS server on the loopback address that writes what a test tells it to, broken framing included. Its certificate
 * is for {@code localhost}, {@code up.test}, {@code cdn.test}, {@code auth.test} and {@code xn--bcher-kva.test}.
 */
@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // addresses are what is tested
public final class TestUpstream implements Closeable {

    /** Answers one request on an open connection. */
    @FunctionalInterface
    interface Handler {
        void answer(TestUpstream server, OutputStream out) throws IOException;
    }

    /** Answers one request by its head, for requests that come at once. */
    @FunctionalInterface
    public interface HeadHandler {
        void answer(String head, OutputStream out) throws IOException;
    }

    @FunctionalInterface
    private interface Exchange {
        void answer(TestUpstream server, String head, OutputStream out) throws IOException;
    }

    /** Limits that no test reaches. */
    static final Timeouts LONG = Timeouts.withBody(Duration.ofSeconds(30));

    /** Where every server listens. */
    static final InetAddress ADDRESS = InetAddress.ofLiteral("127.0.0.1");

    /** Every name leads to the servers. */
    static final Lookup LOOPBACK = host -> new InetAddress[] { ADDRESS };

    static final RefusalListener IGNORE = (host, cause) -> {
    };

    private static final Key KEY = Key.generate();

    private final ServerSocket socket;
    private final Exchange exchange;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<Socket> accepted = new CopyOnWriteArrayList<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final Semaphore ended = new Semaphore(0);
    private final CountDownLatch closed = new CountDownLatch(1);
    private final Thread accepting;

    /** A server that answers every request as the handler does. */
    TestUpstream(final Handler handler) throws IOException {
        this((server, _, out) -> handler.answer(server, out));
    }

    private TestUpstream(final Exchange exchange) throws IOException {
        this.exchange = exchange;
        this.socket = KEY.context().getServerSocketFactory().createServerSocket(0, 50, ADDRESS);
        this.accepting = Thread.ofVirtual().start(this::accept);
    }

    /** A server that answers each path with what is given for it, and every other with a 404. */
    public static TestUpstream serving(final Map<String, String> answers) throws IOException {
        return byHead((head, out) -> send(out, answers.getOrDefault(requested(head), status(404))));
    }

    /** A 401 that asks with this {@code WWW-Authenticate}. */
    public static String asking(final String challenge) {
        return response(401, "", "WWW-Authenticate: " + challenge, "Content-Length: 0");
    }

    /** An answer of this status without a body. */
    public static String status(final int status) {
        return response(status, "", "Content-Length: 0");
    }

    /** A 200 with this body, its length and these headers. */
    public static String file(final String body, final String... more) {
        final var headers = Stream.concat(Stream.of("Content-Length: " + body.length()), Stream.of(more));
        return response(200, body, headers.toArray(String[]::new));
    }

    /** The path that the request with this head asks for. */
    public static String requested(final String head) {
        return head.split(" ", -1)[1];
    }

    /** A server that answers every request by its head. */
    public static TestUpstream byHead(final HeadHandler handler) throws IOException {
        return new TestUpstream((_, head, out) -> handler.answer(head, out));
    }

    /** A server that gives every request the same answer. */
    static TestUpstream answering(final String response) throws IOException {
        return new TestUpstream((server, out) -> send(out, response));
    }

    /** A server that gives its requests these answers in turn, then the last one again. */
    static TestUpstream inTurn(final String... responses) throws IOException {
        return new TestUpstream(
                (server, out) -> send(out, responses[Math.min(server.requests().size(), responses.length) - 1]));
    }

    /** A redirect of this status to this target. */
    public static String redirect(final int status, final String target) {
        return response(status, "", "Location: " + target, "Content-Length: 0");
    }

    /** A head with these lines after the status line, followed by the body. */
    public static String response(final int status, final String body, final String... headers) {
        return "HTTP/1.1 " + status + " Status\r\n"
                + String.join("", List.of(headers).stream().map(header -> header + "\r\n").toList()) + "\r\n" + body;
    }

    public static void send(final OutputStream out, final String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** Sends the start, then the same piece again and again with a pause before each, until the client is gone. */
    public static void trickle(final OutputStream out, final String start, final String piece, final Duration pause)
            throws IOException {
        send(out, start);
        while (true) {
            pause(pause);
            send(out, piece);
        }
    }

    /** A server's slowness, never a way to wait for something. */
    static void pause(final Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static String text(final UpstreamAnswer answer) throws IOException {
        return new String(answer.body().readAllBytes(), StandardCharsets.ISO_8859_1);
    }

    /** The URL answers with {@code content}. */
    static void assertContent(final UpstreamClient client, final URI url) throws IOException {
        try (var answer = client.get(url, "*/*", 100)) {
            assertEquals("content", text(answer));
        }
    }

    /** The failure of the request itself, whose text must be exactly this and carry nothing of the library's. */
    static <T extends IOException> void assertFails(final Class<T> type, final String message,
            final UpstreamClient client, final URI url) {
        final var failure = assertThrows(type, () -> client.get(url, "*/*", 7));
        assertEquals(type, failure.getClass());
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
    }

    /** The server's certificate, for a client to trust. */
    static X509Certificate certificate() {
        return KEY.certificate();
    }

    static List<AddressRange> loopback() {
        return List.of(new AddressRange(InetAddress.ofLiteral("127.0.0.0"), 8),
                new AddressRange(InetAddress.ofLiteral("::1"), 128));
    }

    /** An upstream that may be reached on the loopback address and trusts this server's certificate. */
    public static Upstream upstream(final URI url) {
        return new Upstream(url, Optional.empty(), Set.of(), Set.of(), loopback(), List.of(certificate()),
                url.getRawAuthority());
    }

    /** An upstream at {@code up.test} on the first server, with the second server as {@code cdn.test}. */
    static Upstream upstream(final TestUpstream origin, final TestUpstream cdn,
            final Optional<Credentials> credentials) {
        return new Upstream(origin.url("up.test", "/"), credentials, Set.of(), Set.of("cdn.test:" + cdn.port()),
                loopback(), List.of(certificate()), "up.test:" + origin.port());
    }

    /** An upstream with a login, for tests that send nothing to it. */
    public static Upstream loggingIn(final String url, final String user, final String password) {
        final var parsed = URI.create(url);
        return new Upstream(parsed, Optional.of(new Credentials(user, new Secret(password), false)), Set.of(), Set.of(),
                List.of(), List.of(), parsed.getRawAuthority());
    }

    /** The mirrors that are these paths of this server, {@code /} if none is named. */
    public List<Upstream> mirrors(final String... roots) {
        return Stream.of(roots.length == 0 ? new String[] { "/" } : roots)
                .map(root -> upstream(this.url("localhost", root))).toList();
    }

    /** A client of this upstream whose names all lead to the loopback address. */
    static UpstreamClient clientOf(final Upstream upstream) throws GeneralSecurityException, IOException {
        return new UpstreamClient(upstream, IGNORE, LOOPBACK, LONG);
    }

    /** {@link #LONG}, but with this limit for each read. */
    static Timeouts reading(final Duration read) {
        return new Timeouts(LONG.connect(), read, LONG.answer(), LONG.body());
    }

    public URI url(final String host, final String path) {
        return URI.create("https://" + host + ":" + this.socket.getLocalPort() + path);
    }

    URI url() {
        return this.url("up.test", "/file");
    }

    public int port() {
        return this.socket.getLocalPort();
    }

    /** A client of this server as {@code up.test} with these time limits; all names lead to the loopback address. */
    UpstreamClient client(final Timeouts timeouts) throws GeneralSecurityException, IOException {
        return new UpstreamClient(upstream(this.url()), IGNORE, LOOPBACK, timeouts);
    }

    UpstreamClient client() throws GeneralSecurityException, IOException {
        return this.client(LONG);
    }

    /** The complete heads of the requests so far. */
    public List<String> requests() {
        return this.requests;
    }

    int connections() {
        return this.connections.get();
    }

    /** Waits until every connection accepted so far has ended. */
    public void awaitClosed() throws InterruptedException {
        final var open = this.connections.get();
        assertTrue(this.ended.tryAcquire(open, 30, TimeUnit.SECONDS), "a connection is still open");
        this.ended.release(open);
    }

    /** Keeps a connection silent until the server is closed. */
    void stall() {
        try {
            this.closed.await();
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void accept() {
        while (true) {
            try {
                final var connection = this.socket.accept();
                this.connections.incrementAndGet();
                this.accepted.add(connection);
                Thread.ofVirtual().start(() -> this.serve(connection));
            } catch (final IOException e) {
                // close() ends the loop.
                return;
            }
        }
    }

    private void serve(final Socket connection) {
        try (connection) {
            while (true) {
                final var head = readHead(connection.getInputStream());
                this.requests.add(head);
                this.exchange.answer(this, head, connection.getOutputStream());
                if (connection.isClosed()) {
                    return;
                }
            }
        } catch (final IOException e) {
            // The client went away, or refused the certificate.
            return;
        } finally {
            this.ended.release();
        }
    }

    private static String readHead(final InputStream in) throws IOException {
        final var head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            final var next = in.read();
            if (next < 0) {
                throw new EOFException();
            }
            head.append((char) next);
        }
        return head.toString();
    }

    @Override
    public void close() throws IOException {
        this.closed.countDown();
        this.socket.close();
        try {
            // Until it has ended, it can still accept a connection, which would then be answered.
            this.accepting.join();
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
        for (final var connection : this.accepted) {
            connection.close();
        }
    }

    /** A key made for this run with the JDK's keytool, so that none is committed. */
    private record Key(SSLContext context, X509Certificate certificate) {

        static Key generate() {
            try {
                final var directory = Files.createTempDirectory("upstream-key");
                final var store = directory.resolve("key.p12");
                final var password = UUID.randomUUID().toString();
                try {
                    final var keytool =
                            new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                                    "-genkeypair", "-keyalg", "EC", "-alias", "upstream", "-dname", "CN=localhost",
                                    "-ext",
                                    "SAN=dns:localhost,dns:up.test,dns:cdn.test,dns:auth.test,dns:xn--bcher-kva.test",
                                    "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", password)
                                    .inheritIO().start();
                    if (!keytool.waitFor(1, TimeUnit.MINUTES) || keytool.exitValue() != 0) {
                        throw new IllegalStateException("keytool failed");
                    }
                    return load(store, password.toCharArray());
                } finally {
                    Files.deleteIfExists(store);
                    Files.delete(directory);
                }
            } catch (final IOException | GeneralSecurityException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        private static Key load(final Path file, final char[] password) throws IOException, GeneralSecurityException {
            final var store = KeyStore.getInstance(file.toFile(), password);
            final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password);
            final var context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);
            return new Key(context, (X509Certificate) store.getCertificate("upstream"));
        }
    }
}
