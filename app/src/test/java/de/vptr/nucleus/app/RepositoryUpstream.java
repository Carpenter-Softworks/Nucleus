package de.vptr.nucleus.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import de.vptr.nucleus.core.digest.Digest;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;

/**
 * An HTTPS server on {@code localhost} that stands for the upstreams, and the configuration that names it: the Maven
 * repository {@code releases} with the mirrors {@code /one/} and {@code /two/}, denied versions and denied files, the
 * repository {@code restricted} with the mirror {@code /restricted/}, which needs a token, the NVD repository
 * {@code nvd} with the mirror {@code /nvd/}, a denied feed and a denied {@code .meta}, the npm repository {@code npm}
 * with the mirror {@code /npm/}, a denied scope, package and version, the p2 repository {@code p2} with the mirror
 * {@code /p2/}, a denied version of a plugin and a denied directory, the p2 repository {@code p2-restricted} with the
 * mirror {@code /p2-restricted/}, which needs a token, the PyPI repository {@code pypi} with the mirror {@code /pypi/},
 * whose files are below {@code /files/}, a denied project and a denied file, and the repository {@code oci} of a format
 * that is not served yet. All are below paths of {@code npm.example.org}, and the web UI is at {@code ui.example.org}.
 * A path without an answer gets a 404. All files are in a temporary directory.
 */
@SuppressWarnings("NullAway.Init") // start() sets the fields, before anything else is called.
public final class RepositoryUpstream implements QuarkusTestResourceLifecycleManager {

    /** The {@code publicUrl} of {@code npm}. */
    static final String NPM = "https://npm.example.org/npm/";
    static final String FULL = "application/json";
    static final String ABBREVIATED = "application/vnd.npm.install-v1+json";
    /** The {@code publicUrl} of {@code pypi}. */
    static final String PYPI = "https://npm.example.org/pypi/";
    static final String JSON_PAGE = "application/vnd.pypi.simple.v1+json";

    /** A request that the server got. */
    record Seen(String path, Headers headers) {
    }

    /** Tokens in the form nucleus accepts, made for this run. {@code restricted} lists all but {@link #unlisted}. */
    final String valid = token();
    /** It works as {@link #valid} does. */
    final String second = token();
    /** Its last day is over. */
    final String expired = token();
    /** It works, but {@code restricted} does not list it. */
    final String unlisted = token();
    /** That the proxy asked for the UI's login. */
    final String proof = "nucleus_ui_" + "ab".repeat(32);

    private final Map<String, HttpHandler> answers = new ConcurrentHashMap<>();
    private final List<Seen> requests = new CopyOnWriteArrayList<>();
    private Path directory;
    private HttpsServer server;
    private ExecutorService threads;

    /** A token that no configuration knows, unless it is put there. */
    static String token() {
        final var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return "nucleus_" + HexFormat.of().formatHex(bytes);
    }

    /** A file of a release, by its path below the repository. */
    static String artifact() {
        final var name = "a" + UUID.randomUUID().toString().replace("-", "");
        return "com/example/" + name + "/1.0/" + name + "-1.0.jar";
    }

    /** A package of its own. */
    static String packageName() {
        return "p" + UUID.randomUUID().toString().replace("-", "");
    }

    /** The link to the tarball of a version below the URL of an npm repository. */
    static String link(final String repository, final String name, final String version) {
        return "%s%s/-/%s-%s.tgz".formatted(repository, name, name.substring(name.indexOf('/') + 1), version);
    }

    /**
     * The document of a package in the representation of this type, which it names, with the tarball of each version
     * linked below this URL of a repository. It is as compact as nucleus writes it.
     */
    static byte[] document(final String name, final String type, final String repository, final String... versions) {
        final var listed = Stream.of(versions).map(
                version -> "\"%s\":{\"dist\":{\"tarball\":\"%s\"}}".formatted(version, link(repository, name, version)))
                .collect(Collectors.joining(","));
        return "{\"name\":\"%s\",\"type\":\"%s\",\"versions\":{%s}}".formatted(name, type, listed)
                .getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * What a PyPI page says of a file with this content, linked below this URL, with the SHA-256 of its metadata if it
     * has any. It is as compact as nucleus writes it.
     */
    static String entry(final String files, final String filename, final byte[] content,
            final Optional<byte[]> metadata) {
        return "{\"filename\":\"%s\",\"hashes\":{\"sha256\":\"%s\"},\"url\":\"%s%s\",\"core-metadata\":%s}".formatted(
                filename, Digest.sha256Of(content).hex(), files, filename,
                metadata.map(bytes -> "{\"sha256\":\"" + Digest.sha256Of(bytes).hex() + "\"}").orElse("false"));
    }

    /** The JSON page of a project with these entries. */
    static byte[] page(final String project, final String... entries) {
        return "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"%s\",\"files\":[%s]}"
                .formatted(project, String.join(",", entries)).getBytes(StandardCharsets.US_ASCII);
    }

    static String sha1(final byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(content));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Map<String, String> start() {
        try {
            this.directory = Files.createTempDirectory("repository-upstream");
            this.server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            this.server.setHttpsConfigurator(new HttpsConfigurator(this.tlsContext()));
            this.threads = Executors.newVirtualThreadPerTaskExecutor();
            this.server.setExecutor(this.threads);
            this.server.createContext("/", this::handle);
            this.server.start();
            Files.createDirectory(this.store());
            return Map.of("nucleus.config.file", this.configuration().toString());
        } catch (final IOException | GeneralSecurityException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void inject(final TestInjector injector) {
        injector.injectIntoFields(this, new TestInjector.MatchesType(RepositoryUpstream.class));
    }

    @Override
    public void stop() {
        this.server.stop(0);
        this.threads.shutdownNow();
        try (var files = Files.walk(this.directory)) {
            for (final var file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The store directory that the configuration names. */
    Path store() {
        return this.directory.resolve("store");
    }

    /** Answers requests for this path as the handler does. */
    void answer(final String path, final HttpHandler handler) {
        this.answers.put(path, handler);
    }

    /** Answers requests for this path with a 200 and these bytes. */
    void publish(final String path, final byte[] body, final String... contentType) {
        this.answer(path, exchange -> send(exchange, body, contentType));
    }

    /**
     * Answers requests for this path with a 200 and these bytes, the last of which is held back until the returned
     * latch is counted down.
     */
    CountDownLatch holdLastByte(final String path, final byte[] body) {
        final var release = new CountDownLatch(1);
        this.answer(path, exchange -> {
            exchange.sendResponseHeaders(200, body.length);
            final var response = exchange.getResponseBody();
            response.write(body, 0, body.length - 1);
            response.flush();
            try {
                release.await();
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
            response.write(body, body.length - 1, 1);
            exchange.close();
        });
        return release;
    }

    private static void send(final HttpExchange exchange, final byte[] body, final String... contentType)
            throws IOException {
        for (final var type : contentType) {
            exchange.getResponseHeaders().add("Content-Type", type);
        }
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    int port() {
        return this.server.getAddress().getPort();
    }

    /** The URL of the mirror of this name, such as {@code npm}, all of which are on one server. */
    String mirror(final String name) {
        return "https://localhost:%d/%s/".formatted(this.port(), name);
    }

    /**
     * Puts the document of a package on the mirror of {@code npm}: the abbreviated one for a request that asks for it,
     * the full one otherwise.
     */
    void publishPackage(final String name, final String... versions) {
        this.answer("/npm/" + name.replace("/", "%2f"), exchange -> {
            final var type =
                    exchange.getRequestHeaders().getFirst("Accept").startsWith(ABBREVIATED) ? ABBREVIATED : FULL;
            send(exchange, document(name, type, this.mirror("npm"), versions), type);
        });
    }

    /** Puts a tarball and the document of its version, which names its SHA-1, on the mirror of {@code npm}. */
    void publishTarball(final String name, final String version, final byte[] content) {
        final var link = link(this.mirror("npm"), name, version);
        this.publish(URI.create(link).getRawPath(), content);
        this.publish("/npm/" + name.replace("/", "%2f") + "/" + version,
                "{\"version\":\"%s\",\"dist\":{\"tarball\":\"%s\",\"shasum\":\"%s\"}}"
                        .formatted(version, link, sha1(content)).getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Puts the document of this name, such as {@code content}, on a p2 mirror, packed as a JAR or as plain XML.
     *
     * @param directory
     *            of the mirror and below it, such as {@code p2/} or {@code p2/nested/}
     */
    void publishDocument(final String directory, final String name, final boolean packed, final String document) {
        if (packed) {
            this.publish("/" + directory + name + ".jar", P2Documents.jar(name + ".xml", document),
                    "application/java-archive");
        } else {
            this.publish("/" + directory + name + ".xml", document.getBytes(StandardCharsets.UTF_8), "text/xml");
        }
    }

    /**
     * Puts an artifact on a p2 mirror, and in its directory the packed artifacts document that lists it alone.
     *
     * @param directory
     *            as for {@link #publishDocument}
     */
    void publishBundle(final String directory, final String file, final byte[] content) {
        this.publish("/" + directory + file, content);
        this.publishDocument(directory, "artifacts", true, P2Documents.artifacts(P2Documents.listed(file, content)));
    }

    /** The URL below which the pages of the mirror of {@code pypi} link their files. */
    String pypiFiles() {
        return "https://localhost:%d/files/".formatted(this.server.getAddress().getPort());
    }

    /**
     * Puts the page of a project on the mirror of {@code pypi}, which lists this one file with its metadata, and both
     * files where the page links them.
     */
    void publishProject(final String project, final String filename, final byte[] content, final byte[] metadata) {
        this.publishPage(project, entry(this.pypiFiles(), filename, content, Optional.of(metadata)));
        this.publish("/files/" + filename, content, "application/x-wheel");
        this.publish("/files/" + filename + ".metadata", metadata, "text/x-metadata");
    }

    /** Puts the page of a project with these entries on the mirror of {@code pypi}. */
    void publishPage(final String project, final String... entries) {
        this.publish("/pypi/" + project + "/", page(project, entries), JSON_PAGE);
    }

    /** The content packed as NVD packs a feed. */
    static byte[] gzip(final byte[] content) {
        final var packed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(packed)) {
            gzip.write(content);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return packed.toByteArray();
    }

    /** The {@code .meta} of a feed with this packed length and these unpacked bytes, as NVD writes it. */
    static byte[] meta(final long gzSize, final byte[] unpacked) {
        return meta(gzSize, unpacked, "2026-12-25T18:00:09-05:00");
    }

    /** The same with this {@code lastModifiedDate}. */
    static byte[] meta(final long gzSize, final byte[] unpacked, final String date) {
        final var hash = Digest.sha256Of(unpacked).hex().toUpperCase(Locale.ROOT);
        return ("lastModifiedDate:" + date + "\r\nsize:" + unpacked.length + "\r\nzipSize:1\r\ngzSize:" + gzSize
                + "\r\nsha256:" + hash + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    /** Puts a packed feed and this {@code .meta} on the NVD mirror, under the feed's name such as {@code 2024}. */
    void publishFeed(final String feed, final byte[] meta, final byte[] packed) {
        this.publish("/nvd/nvdcve-2.0-" + feed + ".meta", meta, "text/plain");
        this.publish("/nvd/nvdcve-2.0-" + feed + ".json.gz", packed, "application/x-gzip");
    }

    /** Puts a new artifact with its SHA-1 on a mirror and returns its path below the repository. */
    String publishArtifact(final String mirror, final byte[] content) {
        final var file = artifact();
        this.publishArtifact(mirror, file, content);
        return file;
    }

    /** Puts an artifact with its SHA-1 on a mirror. */
    void publishArtifact(final String mirror, final String file, final byte[] content) {
        this.publish("/" + mirror + "/" + file, content);
        this.publish("/" + mirror + "/" + file + ".sha1", sha1(content).getBytes(StandardCharsets.US_ASCII));
    }

    /** Answers requests for this path with this status and no body. */
    void refuse(final String path, final int status) {
        this.answer(path, exchange -> {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
    }

    /** The requests since the last {@link #forgetRequests}, in the order they came. */
    List<Seen> requests() {
        return this.requests;
    }

    /** The paths of {@link #requests}. SHA-512 and SHA-256 are asked for at once, and always listed in that order. */
    List<String> paths() {
        final var paths = new ArrayList<>(this.requests.stream().map(Seen::path).toList());
        for (var i = 1; i < paths.size(); i++) {
            if (paths.get(i - 1).endsWith(".sha256") && paths.get(i).endsWith(".sha512")) {
                Collections.swap(paths, i - 1, i);
            }
        }
        return paths;
    }

    void forgetRequests() {
        this.requests.clear();
    }

    /** Forgets all answers and requests. */
    void reset() {
        this.answers.clear();
        this.forgetRequests();
    }

    private void handle(final HttpExchange exchange) throws IOException {
        final var path = exchange.getRequestURI().getRawPath();
        this.requests.add(new Seen(path, exchange.getRequestHeaders()));
        final var handler = this.answers.get(path);
        if (handler == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        } else {
            handler.handle(exchange);
        }
    }

    /** With a key made for this run with the JDK's keytool, whose certificate goes to {@code ca.pem}. */
    private SSLContext tlsContext() throws IOException, GeneralSecurityException, InterruptedException {
        final var file = this.directory.resolve("key.p12");
        final var password = UUID.randomUUID().toString();
        final var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-keyalg", "EC", "-alias", "upstream", "-dname", "CN=localhost", "-ext",
                "SAN=dns:localhost", "-keystore", file.toString(), "-storetype", "PKCS12", "-storepass", password)
                .inheritIO().start();
        if (!keytool.waitFor(1, TimeUnit.MINUTES) || keytool.exitValue() != 0) {
            throw new IllegalStateException("keytool failed");
        }
        final var store = KeyStore.getInstance(file.toFile(), password.toCharArray());
        final var certificate = Base64.getMimeEncoder(64, new byte[] { '\n' })
                .encodeToString(store.getCertificate("upstream").getEncoded());
        Files.writeString(this.directory.resolve("ca.pem"),
                "-----BEGIN CERTIFICATE-----\n" + certificate + "\n-----END CERTIFICATE-----\n",
                StandardCharsets.US_ASCII);
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password.toCharArray());
        final var context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }

    private static String hash(final String token) {
        return Digest.sha256Of(token.getBytes(StandardCharsets.US_ASCII)).hex();
    }

    /** A quota of 17 MiB makes 1 MiB the largest file, a 17th of it. */
    private Path configuration() throws IOException {
        final var upstream = """
                      - url: https://localhost:%d/%%s/
                        privateAddresses: ['127.0.0.0/8', '::1/128']
                        caFile: '%s'
                """.formatted(this.port(), this.directory.resolve("ca.pem"));
        final var token = """
                  %s:
                    sha256: '%s'
                    expires: %s
                """;
        return Files.writeString(this.directory.resolve("nucleus.yaml"),
                """
                        repositories:
                          releases:
                            format: maven
                            publicUrl: https://npm.example.org/maven/
                            access: [anonymous]
                            quota: 17 MiB
                            deniedPaths:
                              - com/example/denied/1.0
                              - com/example/denied/2.0-SNAPSHOT
                              - com/example/one-file/1.0/one-file-1.0.jar
                              - com/example/one-file/maven-metadata.xml
                            upstreams:
                        %s%s  restricted:
                            format: maven
                            publicUrl: https://npm.example.org/restricted/
                            access: [valid, second, expired]
                            deniedPaths: [com/example/denied/1.0]
                            upstreams:
                        %s  nvd:
                            format: nvd
                            publicUrl: https://npm.example.org/nvd/
                            access: [anonymous]
                            quota: 17 MiB
                            deniedPaths: [nvdcve-2.0-2003.json.gz, nvdcve-2.0-2005.meta]
                            upstreams:
                        %s  npm:
                            format: npm
                            publicUrl: https://npm.example.org/npm/
                            access: [anonymous]
                            quota: 17 MiB
                            deniedPaths: ['@denied', denied-package, one-version/1.0.0]
                            upstreams:
                        %s  p2:
                            format: p2
                            publicUrl: https://npm.example.org/p2/
                            access: [anonymous]
                            quota: 17 MiB
                            deniedPaths: [plugins/org.example.denied/1.0.0, denied-directory]
                            upstreams:
                        %s  p2-restricted:
                            format: p2
                            publicUrl: https://npm.example.org/p2-restricted/
                            access: [valid]
                            upstreams:
                        %s  pypi:
                            format: pypi
                            publicUrl: https://npm.example.org/pypi/
                            access: [anonymous]
                            deniedPaths: [denied-project, one-file/one_file-1.0+local-py3-none-any.whl]
                            upstreams:
                        %s  oci:
                            format: oci
                            publicUrl: https://npm.example.org/oci/
                            access: [anonymous]
                            upstreams:
                        %sstore:
                          directory: '%s'
                          quota: 1 GiB
                        ui:
                          host: ui.example.org
                          proofSha256: '%s'
                        tokens:
                        %s%s%s%s""".formatted(upstream.formatted("one"), upstream.formatted("two"),
                        upstream.formatted("restricted"), upstream.formatted("nvd"), upstream.formatted("npm"),
                        upstream.formatted("p2"), upstream.formatted("p2-restricted"), upstream.formatted("pypi"),
                        upstream.formatted("oci"), this.store(), hash(this.proof),
                        token.formatted("valid", hash(this.valid), "9999-12-31"),
                        token.formatted("second", hash(this.second), "9999-12-31"),
                        token.formatted("expired", hash(this.expired), "2000-01-01"),
                        token.formatted("unlisted", hash(this.unlisted), "9999-12-31")));
    }
}
