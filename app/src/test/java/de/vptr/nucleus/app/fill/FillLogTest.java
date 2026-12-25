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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import javax.xml.stream.XMLStreamException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.FetchDeniedException;
import de.vptr.nucleus.core.upstream.UpstreamClient;

class FillLogTest {

    private static final ResourceKey KEY = new ResourceKey("releases", "https://upstream.example", "a/b.jar");
    private static final String START = "WARN No content: ";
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
        final var upstream =
                new Upstream(URI.create("https://upstream.example/"), Optional.empty(), Set.of(), List.of(), List.of());
        try (var client = new UpstreamClient(upstream, new FillLog(), Duration.ofMinutes(1))) {
            return assertThrows(FetchDeniedException.class,
                    () -> client.get(URI.create("http://upstream.example/"), "*/*", 1));
        }
    }

    @Test
    void namesTheCopyThatStandsInForFailedRefresh() {
        try (var log = new LogCapture()) {
            new FillLog().stale(KEY, Instant.parse("2026-12-25T10:11:12Z"),
                    new IOException("The fill", new TimeoutException("too\nslow")));
            assertEquals(
                    List.of("WARN Refresh failed, serving the copy of 2026-12-25T10:11:12Z: IOException: The fill, "
                            + "caused by TimeoutException: too?slow" + END),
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
        for (final var event : List.of(new UntrustedContentException("wrong digest"), denied())) {
            for (final var failure : List.of(event, new IOException(event),
                    new IOException("The fill", new ExecutionException(event)))) {
                final var entry = log(KEY, failure);
                assertTrue(entry.startsWith("WARN Security event, no content: ") && entry.endsWith(END), entry);
                assertTrue(entry.contains(event.getClass().getSimpleName() + ": " + event.getMessage()), entry);
            }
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
        final var json = assertThrows(IOException.class, () -> {
            try (var parser = Parsers.json(new ByteArrayInputStream("secret".getBytes(UTF_8)))) {
                parser.nextToken();
            }
        });
        assertTrue(String.valueOf(json.getMessage()).contains("secret"), "the case this test is for");
        assertEquals("JsonParseException: message withheld", log(json));
        final var xml = assertThrows(XMLStreamException.class,
                () -> Parsers.xml(new ByteArrayInputStream("<secret".getBytes(UTF_8))).nextTag());
        assertEquals("IOException: The metadata, caused by XMLStreamException: message withheld",
                log(new IOException("The metadata", xml)));
        assertEquals("IOException: message withheld, caused by XMLStreamException: message withheld",
                log(new IOException(xml)));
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
