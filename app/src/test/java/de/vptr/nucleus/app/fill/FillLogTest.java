package de.vptr.nucleus.app.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.store.ResourceKey;

class FillLogTest {

    private static final ResourceKey KEY = new ResourceKey("releases", "https://upstream.example", "a/b.jar");
    private static final String START =
            "WARN No content for ResourceKey[repository=releases, upstream=https://upstream.example, path=a/b.jar]: ";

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
        assertTrue(entry.startsWith(START), entry);
        return entry.substring(START.length());
    }

    @Test
    void namesTheResourceAndEveryReason() {
        assertEquals(
                "IOException: 100% wrong, caused by IllegalStateException: closed, caused by TimeoutException: null",
                log(new IOException("100% wrong", new IllegalStateException("closed", new TimeoutException()))));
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
        assertFalse(entry.contains("nucleus"), entry);
    }

    @Test
    void keepsTheMessageAroundAnSqlException() {
        assertEquals("IOException: The index, caused by SQLException: SQL state 28P01",
                log(new IOException("The index", refusedLogin())));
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
        assertEquals(START.replace("a/b.jar", "a?b?c") + "IOException: null",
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
