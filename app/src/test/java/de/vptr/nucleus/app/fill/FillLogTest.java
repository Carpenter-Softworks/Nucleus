package de.vptr.nucleus.app.fill;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipException;

import javax.xml.stream.XMLStreamException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonParseException;

import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.store.DeniedException;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.FetchDeniedException;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.UpstreamClient;

class FillLogTest {

    private static final ResourceKey KEY = new ResourceKey("releases", "https://upstream.example", "a/b.jar");
    private static final Upstream UPSTREAM = new Upstream(URI.create("https://upstream.example/"), Optional.empty(),
            Set.of(), Set.of(), List.of(), List.of(), "upstream.example");
    private static final String START = "WARN No content: ";
    private static final String LATER = "WARN Later mirror answered, its content can be older: ";
    private static final String LEFT_OUT = "WARN Left out of a document: ";
    private static final String END =
            "; for ResourceKey[repository=releases, upstream=https://upstream.example, path=a/b.jar]";

    /** As PostgreSQL's driver words it. */
    private static SQLException refusedLogin() {
        return new SQLException("FATAL: password authentication failed for user \"nucleus\"", "28P01");
    }

    private static String log(final ResourceKey key, final IOException cause) {
        try (var log = new LogCapture()) {
            new FillLog().failed(key, cause);
            assertEquals(1, log.entries().size());
            return log.entries().getFirst();
        }
    }

    private static String log(final IOException cause) {
        final var entry = log(KEY, cause);
        assertTrue(entry.startsWith(START) && entry.endsWith(END), entry);
        return entry.substring(START.length(), entry.length() - END.length());
    }

    /** Only the client can make one, so it is asked for a URL that it refuses before any connection. */
    private static IOException denied() throws GeneralSecurityException, IOException {
        try (var client = new UpstreamClient(UPSTREAM, new FillLog(), Duration.ofMinutes(1))) {
            return assertThrows(FetchDeniedException.class,
                    () -> client.get(URI.create("http://upstream.example/"), "*/*", 1));
        }
    }

    @Test
    void namesTheCopyThatStandsInForFailedRefresh() {
        try (var log = new LogCapture()) {
            new FillLog().stale(KEY, Instant.parse("2026-12-25T10:11:12Z"),
                    new IOException("The fill", new TimeoutException("too\nslow")));
            // Refused content alone is no security event.
            new FillLog().stale(KEY, Instant.parse("2026-12-25T10:11:12Z"), new RefusedContentException("a web page"));
            assertEquals(List.of(
                    "WARN Refresh failed, serving the copy of 2026-12-25T10:11:12Z: IOException: The fill, "
                            + "caused by TimeoutException: too?slow" + END,
                    "WARN Refresh failed, serving the copy of 2026-12-25T10:11:12Z: "
                            + "RefusedContentException: a web page" + END),
                    log.entries());
        }
    }

    @ParameterizedTest
    @CsvSource({ "true, kept", "false, dropped" })
    void marksRemovalUpstreamAsSecurityEvent(final boolean kept, final String told) {
        try (var log = new LogCapture()) {
            new FillLog().gone(KEY, kept, new IOException("upstream.example: 404"));
            assertEquals(List.of("WARN Security event, removed upstream, copy " + told
                    + ": IOException: upstream.example: 404" + END), log.entries());
        }
    }

    @Test
    void marksSecurityEvents() throws GeneralSecurityException, IOException {
        final var document = assertThrows(RefusedDocumentException.class,
                () -> Parsers.xml("<!DOCTYPE a><a/>".getBytes(UTF_8), _ -> ""));
        for (final var event : List.of(new UntrustedContentException("wrong digest"), denied(), document,
                new DeniedException("a"))) {
            for (final var failure : List.of(event, new IOException(event),
                    new IOException("The fill", new ExecutionException(event)))) {
                final var entry = log(KEY, failure);
                assertTrue(entry.startsWith("WARN Security event, no content: ") && entry.endsWith(END), entry);
                assertTrue(entry.contains(event.getClass().getSimpleName() + ": " + event.getMessage()), entry);
                try (var log = new LogCapture()) {
                    new FillLog().stale(KEY, Instant.EPOCH, failure);
                    final var stale = log.entries().getFirst();
                    assertTrue(stale.startsWith(
                            "WARN Security event, refresh refused, serving the copy of 1970-01-01T00:00:00Z: ")
                            && stale.endsWith(END), stale);
                }
            }
        }
    }

    @Test
    void marksRefusedDocumentAsSecurityEvent() {
        final var refused = assertThrows(RefusedDocumentException.class,
                () -> Parsers.xml("<!DOCTYPE secret><secret/>".getBytes(UTF_8), _ -> ""));
        assertEquals(
                "WARN Security event, no content: IOException: The metadata, caused by "
                        + "RefusedDocumentException: A DOCTYPE, which is not read" + END,
                log(KEY, new IOException("The metadata", refused)));
        final var json = assertThrows(RefusedDocumentException.class, () -> {
            try (var parser = Parsers.json(new ByteArrayInputStream("secret".getBytes(UTF_8)))) {
                parser.nextToken();
            }
        });
        assertEquals("WARN Security event, no content: RefusedDocumentException: JSON that is not well-formed" + END,
                log(KEY, json));
    }

    /** A refusal as the fills and requests report it. */
    private static IOException denial(final String rule) {
        return new IOException("A deny rule names the resource", new DeniedException(rule));
    }

    private static ResourceKey key(final String repository, final String path) {
        return new ResourceKey(repository, "https://upstream.example", path);
    }

    @Test
    void namesTheRuleAsSecurityEvent() {
        assertEquals("WARN Security event, no content: IOException: A deny rule names the resource, caused by "
                + "DeniedException: A deny rule names a" + END, log(KEY, denial("a")));
    }

    @Test
    void logsOneDenialOfRuleEachHour() {
        final var nanos = new AtomicLong(Long.MAX_VALUE - 1);
        final var fillLog = new FillLog(nanos::get);
        try (var log = new LogCapture()) {
            for (var i = 0; i < 5; i++) {
                fillLog.failed(key("releases", "a/" + i), denial("a"));
            }
            assertEquals(1, log.entries().size());
            nanos.addAndGet(Duration.ofHours(1).toNanos() - 1);
            fillLog.failed(KEY, denial("a"));
            assertEquals(1, log.entries().size());
            nanos.incrementAndGet();
            fillLog.failed(KEY, denial("a"));
            fillLog.failed(KEY, denial("a"));
            assertEquals(2, log.entries().size());
        }
    }

    @Test
    void eachRuleOfEachRepositoryHasLinesOfItsOwn() {
        final var fillLog = new FillLog(() -> 0);
        try (var log = new LogCapture()) {
            fillLog.failed(KEY, denial("a"));
            fillLog.failed(KEY, denial("b"));
            fillLog.failed(key("snapshots", "a"), denial("a"));
            assertEquals(3, log.entries().size());
            // Other failures are not held back.
            fillLog.failed(KEY, new IOException("reset"));
            fillLog.failed(KEY, new IOException("reset"));
            assertEquals(5, log.entries().size());
        }
    }

    /**
     * No thread goes on before all of them have read the clock. Even so, a look at the last line's time and a note of
     * the new one that are two steps would only now and then log twice here.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void logsWhatComesAtOnceOnce(final boolean leftOut) throws Exception {
        final var start = new CyclicBarrier(8);
        final var fillLog = new FillLog(() -> {
            try {
                start.await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException | BrokenBarrierException | TimeoutException e) {
                throw new IllegalStateException(e);
            }
            return 0;
        });
        try (var log = new LogCapture(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var calls = IntStream.range(0, start.getParties()).mapToObj(_ -> executor.submit(() -> {
                if (leftOut) {
                    fillLog.leftOut(KEY, "a");
                } else {
                    fillLog.failed(KEY, denial("a"));
                }
            })).toList();
            for (final var call : calls) {
                call.get();
            }
            assertEquals(1, log.entries().size());
        }
    }

    @Test
    void namesTheLaterMirrorThatAnswered() {
        try (var log = new LogCapture()) {
            new FillLog().fromLaterMirror(KEY, "mirror.example");
            assertEquals(List.of(LATER + "mirror.example" + END), log.entries());
        }
    }

    @Test
    void logsOneLineOfLaterMirrorEachHour() {
        final var nanos = new AtomicLong(Long.MAX_VALUE - 1);
        final var fillLog = new FillLog(nanos::get);
        try (var log = new LogCapture()) {
            fillLog.fromLaterMirror(key("releases", "a/1"), "mirror.example");
            nanos.addAndGet(Duration.ofHours(1).toNanos() - 1);
            fillLog.fromLaterMirror(KEY, "mirror.example");
            assertEquals(1, log.entries().size());
            nanos.incrementAndGet();
            fillLog.fromLaterMirror(KEY, "mirror.example");
            fillLog.fromLaterMirror(KEY, "mirror.example");
            assertEquals(2, log.entries().size());
        }
    }

    @Test
    void eachHostOfEachRepositoryHasLinesOfItsOwn() {
        final var fillLog = new FillLog(() -> 0);
        try (var log = new LogCapture()) {
            fillLog.fromLaterMirror(KEY, "mirror.example");
            fillLog.fromLaterMirror(KEY, "other.example");
            fillLog.fromLaterMirror(key("snapshots", "a"), "mirror.example");
            assertEquals(3, log.entries().size());
        }
    }

    /** The rule is spelled like the host. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void denialAndLaterMirrorDoNotUseUpEachOthersTurn(final boolean denialFirst) {
        final var fillLog = new FillLog(() -> 0);
        final Runnable denying = () -> fillLog.failed(KEY, denial("mirror.example"));
        final Runnable answering = () -> fillLog.fromLaterMirror(KEY, "mirror.example");
        try (var log = new LogCapture()) {
            (denialFirst ? denying : answering).run();
            (denialFirst ? answering : denying).run();
            assertEquals(2, log.entries().size());
        }
    }

    @Test
    void namesWhatWasLeftOutOfDocument() {
        try (var log = new LogCapture()) {
            new FillLog().leftOut(KEY, "a reference to elsewhere.example");
            assertEquals(List.of(LEFT_OUT + "a reference to elsewhere.example" + END), log.entries());
        }
    }

    @Test
    void lineOfWhatWasLeftOutIsCleanAndBounded() throws GeneralSecurityException, IOException {
        try (var mirrors = new Mirrors(List.of(UPSTREAM), new FillLog(), Duration.ofMinutes(1));
                var log = new LogCapture()) {
            new FillLog().leftOut(new ResourceKey("releases", mirrors.identity(), "a/b.jar"),
                    "a\nb" + "x".repeat(1_000_000));
            assertEquals(
                    List.of(LEFT_OUT + "a?b" + "x".repeat(497)
                            + "; for ResourceKey[repository=releases, upstream=upstream.example, path=a/b.jar]"),
                    log.entries());
        }
    }

    @Test
    void logsWhatWasLeftOutOnceAnHourForEachRepositoryAndText() {
        final var nanos = new AtomicLong(Long.MAX_VALUE - 1);
        final var fillLog = new FillLog(nanos::get);
        try (var log = new LogCapture()) {
            fillLog.leftOut(key("releases", "a/1"), "a");
            nanos.addAndGet(Duration.ofHours(1).toNanos() - 1);
            fillLog.leftOut(KEY, "a");
            assertEquals(1, log.entries().size());
            fillLog.leftOut(KEY, "b");
            fillLog.leftOut(key("snapshots", "a"), "a");
            assertEquals(3, log.entries().size());
            nanos.incrementAndGet();
            fillLog.leftOut(KEY, "a");
            fillLog.leftOut(KEY, "a");
            assertEquals(4, log.entries().size());
        }
    }

    /** Denials and later mirrors are remembered apart, so neither the bound nor the clean-up reaches them. */
    @Test
    void remembersNoMoreThanThousandTextsThatWereLeftOut() {
        final var nanos = new AtomicLong();
        final var fillLog = new FillLog(nanos::get);
        fillLog.failed(KEY, denial("a"));
        fillLog.fromLaterMirror(KEY, "mirror.example");
        IntStream.range(0, 1000).forEach(i -> fillLog.leftOut(KEY, Integer.toString(i)));
        try (var log = new LogCapture()) {
            fillLog.leftOut(KEY, "one more");
            nanos.addAndGet(Duration.ofHours(1).toNanos() - 1);
            fillLog.leftOut(KEY, "one more");
            fillLog.failed(KEY, denial("a"));
            fillLog.fromLaterMirror(KEY, "mirror.example");
            assertEquals(List.of(), log.entries());
            fillLog.failed(KEY, denial("b"));
            assertEquals(1, log.entries().size());
            nanos.incrementAndGet();
            fillLog.leftOut(KEY, "one more");
            assertEquals(2, log.entries().size());
        }
    }

    @Test
    void boundsWhatWasLeftOutForEachRepository() {
        final var fillLog = new FillLog(() -> 0);
        IntStream.range(0, 1000).forEach(i -> fillLog.leftOut(KEY, Integer.toString(i)));
        try (var log = new LogCapture()) {
            fillLog.leftOut(KEY, "one more");
            fillLog.leftOut(key("snapshots", "a"), "one more");
            assertEquals(1, log.entries().size());
        }
    }

    @Test
    void ordinaryFailureIsNoSecurityEvent() {
        final var entry = log(KEY, new IOException("UntrustedContentException", new TimeoutException()));
        assertTrue(entry.startsWith(START), entry);
    }

    @Test
    void logsRefusedConnectionWithEveryReason() {
        final var reason = new CertificateException("no name matching a\r\nb" + Character.toString(0x202e) + "c");
        try (var log = new LogCapture()) {
            new FillLog().refused("upstream.example:443", new IOException("handshake", reason));
            assertEquals(List.of("WARN Security event, no connection: %s: handshake, caused by %s: "
                    .formatted(IOException.class.getName(), CertificateException.class.getName())
                    + "no name matching a??b?c; for upstream.example:443"), log.entries());
        }
    }

    @Test
    void namesTheResourceAndEveryReason() {
        assertEquals("IOException: 100% wrong, caused by ExecutionException: closed, caused by TimeoutException: null",
                log(new IOException("100% wrong", new ExecutionException("closed", new TimeoutException()))));
    }

    /** In the resource, and in the message of a refusal that counts the downloads of one upstream. */
    @Test
    void leavesOutTheHashOfTheLogin() throws GeneralSecurityException, IOException {
        try (var mirrors = new Mirrors(List.of(UPSTREAM), new FillLog(), Duration.ofMinutes(1))) {
            final var identity = mirrors.identity();
            final var entry =
                    log(new ResourceKey("releases", identity, "a/b.jar"), new IOException("16 from " + identity));
            assertEquals(START + "IOException: 16 from upstream.example"
                    + "; for ResourceKey[repository=releases, upstream=upstream.example, path=a/b.jar]", entry);
        }
    }

    static Stream<IOException> wrappedSqlExceptions() {
        final var refused = refusedLogin();
        return Stream.of(new IOException(refused), new IOException(new IllegalStateException(refused)),
                new IOException("The index: " + refused.getMessage(), new IllegalStateException("closed", refused)));
    }

    @ParameterizedTest
    @MethodSource("wrappedSqlExceptions")
    void tellsTheSqlStateButNotTheUser(final IOException failure) {
        final var entry = log(failure);
        assertTrue(entry.endsWith("caused by SQLException: SQL state 28P01"), entry);
        assertFalse(entry.contains("authentication"), entry);
    }

    @Test
    void keepsTheMessageAroundAnSqlException() {
        assertEquals("IOException: The index, caused by SQLException: SQL state 28P01",
                log(new IOException("The index", refusedLogin())));
    }

    @Test
    void quotesNothingFromBelowAnSqlException() {
        final var driver = new SQLException("The pool", "08001", new IOException(refusedLogin().getMessage()));
        assertEquals("IOException: The index, caused by SQLException: SQL state 08001, "
                + "caused by IOException: message withheld", log(new IOException("The index", driver)));
    }

    @Test
    void withholdsMessageThatRepeatsOneFromBelowAnSqlException() {
        final var root = new IOException(refusedLogin().getMessage());
        assertEquals(
                "IOException: message withheld, caused by SQLException: SQL state 08001, "
                        + "caused by IOException: message withheld",
                log(new IOException("Index: " + root.getMessage(), new SQLException("The pool", "08001", root))));
    }

    @Test
    void quotesNoDocumentThatCannotBeRead() {
        // Parsers.json turns its parser's into a refusal, but a writer's or an unconverted one arrives as it is.
        assertEquals("JsonParseException: message withheld",
                log(new JsonParseException(null, "Unrecognized token 'secret'")));
        // Parsers lets none of the JDK's out, but a reading sees them.
        final var xml = new XMLStreamException("The element secret is not closed");
        assertEquals("IOException: The metadata, caused by XMLStreamException: message withheld",
                log(new IOException("The metadata", xml)));
        assertEquals("IOException: message withheld, caused by XMLStreamException: message withheld",
                log(new IOException(xml)));
        // The JDK's ZIP reader names sizes and checksums that the archive states.
        assertEquals("ZipException: message withheld",
                log(new ZipException("invalid entry CRC (expected 0x1 but got 0x2)")));
    }

    /** The JDK's own frames come first here, and its cause repeats the address. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void namesThePlaceOfDefectInsteadOfItsMessage(final boolean repeated) {
        final var defect = assertThrows(IllegalArgumentException.class, () -> URI.create("https://user:secret@[bad"));
        assertTrue(String.valueOf(defect.getCause()).contains("secret"), "the case this test is for");
        final var entry = log(repeated ? new IOException(defect) : new IOException("The fill", defect));
        assertTrue(entry.matches("IOException: (The fill|message withheld), caused by IllegalArgumentException at "
                + "de\\.vptr\\.nucleus\\.app\\.fill\\.FillLogTest\\.[^ ]+:\\d+, "
                + "caused by URISyntaxException: message withheld"), entry);
        assertEquals(repeated, entry.startsWith("IOException: message withheld"));
    }

    @Test
    void defectOutsideOfOwnCodeHasNoPlace() {
        final var defect = new IllegalStateException("secret");
        defect.setStackTrace(new StackTraceElement[] { new StackTraceElement("Library", "call", null, 1) });
        assertEquals("IOException: The fill, caused by IllegalStateException",
                log(new IOException("The fill", defect)));
    }

    /** CR, LF, NUL, tab, escape, next line, line and paragraph separator, right-to-left override, half a surrogate. */
    @ParameterizedTest
    @ValueSource(ints = { '\r', '\n', 0, '\t', 0x1b, 0x85, 0x2028, 0x2029, 0x202e, 0xd800 })
    void noCharacterBreaksOrDisguisesTheLine(final int character) {
        assertEquals("IOException: a?b", log(new IOException("a" + Character.toString(character) + "b")));
    }

    /** A key refuses control characters itself, but not these. */
    @Test
    void neitherDoesThePath() {
        final var path = "a" + Character.toString(0x2028) + "b" + Character.toString(0x202e) + "c";
        assertEquals(START + "IOException: null" + END.replace("a/b.jar", "a?b?c"),
                log(new ResourceKey("releases", "https://upstream.example", path), new IOException()));
    }

    @Test
    void theLengthIsBounded() {
        final var circle = new IOException("x".repeat(1_000_000));
        circle.initCause(new IOException("y".repeat(1_000_000), circle));
        final var entry = log(circle);
        assertTrue(entry.startsWith("IOException: " + "x".repeat(500) + ", caused by IOException: y"), entry);
        assertTrue(entry.length() < 6000, () -> "length " + entry.length());
    }
}
