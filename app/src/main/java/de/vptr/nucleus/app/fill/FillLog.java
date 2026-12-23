package de.vptr.nucleus.app.fill;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.jboss.logging.Logger;

import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillListener;
import de.vptr.nucleus.core.store.ResourceKey;

/**
 * Logs each failure at WARN as one line of bounded length: the chain of reasons, without a stack trace, and then the
 * resource. That comes last because a client chose its path, which could otherwise pass for a reason or push the real
 * one back. Control and formatting characters are replaced, so that nothing in it breaks the line.
 *
 * <p>
 * Messages are shortened, and some are left out. Of an {@link SQLException} only the SQL state is logged, because a
 * database driver's message can name the user. A {@link RuntimeException} is a defect, and nobody keeps its message
 * free of secrets, so its place in the code is logged instead. The causes of both are held back as well, since they
 * tend to say the same. {@link ContentSource#fetch} has to keep credentials out of all other messages.
 */
public final class FillLog implements FillListener {

    private static final Logger LOG = Logger.getLogger(FillLog.class);
    private static final int MAX_REASONS = 10;
    /** CR and LF are in {@code \p{C}} too, but find-sec-bugs looks for them by name. */
    private static final String UNSAFE = "[\r\n\\p{C}\\p{Zl}\\p{Zp}]";
    private static final String OWN_CODE = "de.vptr.nucleus.";

    @Override
    public void failed(final ResourceKey key, final IOException cause) {
        final var chain = chain(cause).toList();
        final var quotable = chain.stream().takeWhile(reason -> !isHeldBack(reason)).count();
        final var reasons = IntStream.range(0, chain.size()).mapToObj(i -> describe(chain.get(i), i < quotable))
                .collect(Collectors.joining(", caused by "));
        LOG.warn(("No content: " + reasons + "; for " + key).replaceAll(UNSAFE, "?"));
    }

    /** The exception and its causes, which can form a circle. */
    private static Stream<Throwable> chain(final Throwable first) {
        return Stream.iterate(first, Objects::nonNull, Throwable::getCause).limit(MAX_REASONS);
    }

    private static boolean isHeldBack(final Throwable reason) {
        return reason instanceof SQLException || reason instanceof RuntimeException;
    }

    private static String describe(final Throwable reason, final boolean quotable) {
        return reason.getClass().getSimpleName() + switch (reason) {
            case final SQLException e -> ": SQL state " + e.getSQLState();
            case final RuntimeException e -> place(e);
            default ->
                quotable && !repeatsHeldBack(reason) ? ": %.500s".formatted(reason.getMessage()) : ": message withheld";
        };
    }

    /** An exception that wraps another one often repeats its message, so one that is held back can be in there. */
    private static boolean repeatsHeldBack(final Throwable reason) {
        return chain(reason).dropWhile(cause -> !isHeldBack(cause))
                .anyMatch(cause -> String.valueOf(reason.getMessage()).contains(String.valueOf(cause.getMessage())));
    }

    /** Where nucleus's own code was when the exception was made, if it was there at all. */
    private static String place(final RuntimeException defect) {
        return Arrays.stream(defect.getStackTrace()).filter(frame -> frame.getClassName().startsWith(OWN_CODE))
                .findFirst().map(frame -> " at %s.%s:%d".formatted(frame.getClassName(), frame.getMethodName(),
                        frame.getLineNumber()))
                .orElse("");
    }
}
