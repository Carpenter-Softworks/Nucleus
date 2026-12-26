package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Real Maven of each version against nucleus, with content that the tests generate. */
class MavenIT {

    private static final String MAVEN_3_9 = "maven-3.9";

    /** The clients by the service of their image. */
    private static final Map<String, MavenClient> CLIENTS = new LinkedHashMap<>();

    private static Upstream upstream;
    private static Nucleus nucleus;

    @BeforeAll
    static void start() throws IOException, InterruptedException {
        // Nothing is stopped here: Ryuk removes the containers and the network when the
        // test JVM ends, also after a start that failed half way.
        final var network = IsolatedNetwork.create();
        upstream = new Upstream(network);
        nucleus = new Nucleus(network, upstream);
        for (final var version : versions()) {
            CLIENTS.put(version, new MavenClient(network, version));
        }
    }

    static List<String> versions() {
        return List.of(MAVEN_3_9, "maven-3.10", "maven-4");
    }

    @Test
    void buildsWithAllVersionsAtOnce() throws IOException, InterruptedException, ExecutionException {
        final var dependency = published(new Library());
        final var library = published(new Library(dependency));
        final var libraries = List.of(library, dependency);

        final List<Future<MavenClient.Build>> builds;
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            builds = threads
                    .invokeAll(CLIENTS.values()
                            .stream().<Callable<MavenClient.Build>>map(
                                    client -> () -> client.build(Behaviour.PLAIN.segment(), library, Map.of(), "-C"))
                            .toList());
        }

        for (final var future : builds) {
            final var build = future.get();
            assertEquals(0, build.exitCode(), build.output());
            for (final var published : libraries) {
                assertEquals(Optional.of(published.jarSha256()), build.sha256(published.jarPath()), build.output());
            }
        }
        for (final var published : libraries) {
            for (final var path : List.of(published.pomPath(), published.jarPath())) {
                assertEquals(1, asked(Behaviour.PLAIN, path), path);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("versions")
    void cutsOffWrongByte(final String version) throws IOException, InterruptedException {
        assertCutOff(version, Behaviour.CORRUPT, "Security event, no content: UntrustedContentException");
    }

    @ParameterizedTest
    @MethodSource("versions")
    void cutsOffWhatTheUpstreamCutsShort(final String version) throws IOException, InterruptedException {
        assertCutOff(version, Behaviour.TRUNCATED, "No content: BrokenBodyException");
    }

    @ParameterizedTest
    @MethodSource("versions")
    void downloadsAgainAfterInterruption(final String version) throws IOException, InterruptedException {
        final var library = published(new Library());

        final var first = client(version).build(Behaviour.INTERRUPTED.segment(), library, Map.of(), "-C");
        assertNotEquals(0, first.exitCode(), first.output());
        final var last = first.again();

        assertEquals(0, last.exitCode(), last.output());
        assertEquals(Optional.of(library.jarSha256()), last.sha256(library.jarPath()), last.output());
        // Once cut off and once whole: an upstream that cut nothing off would be asked once.
        assertEquals(2, asked(Behaviour.INTERRUPTED, library.jarPath()), version);
    }

    @Test
    void followsRedirectToAnotherHost() throws IOException, InterruptedException {
        final var library = published(new Library());

        final var build = client(MAVEN_3_9).build(Behaviour.MOVED.segment(), library, Map.of(), "-C");

        assertEquals(0, build.exitCode(), build.output());
        final var requests = upstream.requests();
        for (final var request : List.of("upstream:8443 /" + Behaviour.MOVED.segment() + "/" + library.jarPath(),
                "files:8443 /" + Behaviour.PLAIN.segment() + "/" + library.jarPath())) {
            assertTrue(requests.contains(request), request);
        }
    }

    @ParameterizedTest
    @MethodSource("versions")
    void readsRestrictedRepositoryWithTokenOnly(final String version) throws IOException, InterruptedException {
        final var library = published(new Library());
        final var client = client(version);
        final var token = nucleus.token();

        final var allowed = client.build(Nucleus.RESTRICTED, library, Map.of("NUCLEUS_TOKEN", token), "-C");
        // Maven 3 leaves the status out of its ordinary output.
        final var refused = client.build(Nucleus.RESTRICTED, library, Map.of(), "-X");

        assertFalse(allowed.output().contains(token), version + ": the token was found");
        assertEquals(0, allowed.exitCode(), allowed.output());
        assertNotEquals(0, refused.exitCode(), refused.output());
        assertTrue(Pattern.compile("(status code|HTTP Status): 401").matcher(refused.output()).find(),
                refused.output());
        // The line of the download that carried the token: without it, the log was read too early.
        final var download = "\"GET /" + Nucleus.RESTRICTED + "/" + library.jarPath() + " HTTP/1.1\" 200 ";
        final var log = logWith(download);
        assertTrue(log.contains(download), version + ": " + download);
        final var sha256 = Library.checksum("SHA-256", token.getBytes(StandardCharsets.US_ASCII));
        final var login = Base64.getEncoder()
                .encodeToString((MavenClient.USER + ":" + token).getBytes(StandardCharsets.US_ASCII));
        assertFalse(log.contains(token), version + ": the token was found");
        assertFalse(log.contains(sha256), version + ": the SHA-256 of the token was found");
        assertFalse(log.contains(login), version + ": the Basic login was found");
        assertFalse(log.contains(MavenClient.USER), version + ": the user name was found");
    }

    private static MavenClient client(final String version) {
        return Objects.requireNonNull(CLIENTS.get(version), version);
    }

    private static Library published(final Library library) {
        library.files().forEach(upstream::publish);
        return library;
    }

    /** Returns how often the upstream was asked for a file under a behaviour, by its name {@code upstream}. */
    private static long asked(final Behaviour behaviour, final String path) {
        final var request = "upstream:8443 /" + behaviour.segment() + "/" + path;
        return upstream.requests().stream().filter(request::equals).count();
    }

    /**
     * Returns nucleus's log once it holds each text, or as it is after five seconds: a line can follow the response.
     */
    private static String logWith(final String... texts) throws InterruptedException {
        final var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        var log = nucleus.log();
        while (!Stream.of(texts).allMatch(log::contains) && System.nanoTime() < deadline) {
            Thread.sleep(Duration.ofMillis(100));
            log = nucleus.log();
        }
        return log;
    }

    /**
     * A build that only warns about checksums fails because nucleus cut off a response that it had begun with 200. The
     * event is how nucleus's line about the jar starts.
     */
    private static void assertCutOff(final String version, final Behaviour behaviour, final String event)
            throws IOException, InterruptedException {
        final var library = published(new Library());

        final var build = client(version).build(behaviour.segment(), library, Map.of(), "-c");

        assertNotEquals(0, build.exitCode(), build.output());
        assertTrue(build.output().contains("Premature end of Content-Length delimited message body"), build.output());
        assertEquals(Optional.empty(), build.sha256(library.jarPath()), build.output());
        final var path = "path=" + library.jarPath() + "]";
        final var request = "\"GET /" + behaviour.segment() + "/" + library.jarPath() + " HTTP/1.1\" ";
        final var lines = logWith(path, request).lines().filter(line -> line.contains(library.jarPath())).toList();
        assertTrue(lines.stream().anyMatch(line -> line.contains(event) && line.contains(path)),
                version + ": " + lines);
        final var answers = lines.stream().filter(line -> line.contains(request)).toList();
        assertFalse(answers.isEmpty(), version + ": " + lines);
        assertTrue(answers.stream().allMatch(line -> line.contains(request + "200 ")), version + ": " + answers);
    }
}
