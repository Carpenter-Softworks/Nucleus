package de.vptr.nucleus.app.fill;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jboss.logging.Logger;

import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillListener;
import de.vptr.nucleus.core.store.ResourceKey;

/**
 * Logs each failure at WARN as one line of bounded length: the resource and the chain of reasons, without a stack
 * trace.
 *
 * <p>
 * A reason can quote an upstream, and the path comes from a client, so every character that could break the line or
 * disguise it is replaced. Of an {@link SQLException} only the SQL state is logged, because a database driver's message
 * can name the user. Other messages are logged as they are: {@link ContentSource#fetch} has to keep credentials out of
 * its own.
 */
public final class FillLog implements FillListener {

    private static final Logger LOG = Logger.getLogger(FillLog.class);
    private static final int MAX_REASONS = 10;
    /** CR and LF are in {@code \p{C}} too, but find-sec-bugs looks for them by name. */
    private static final String UNSAFE = "[\r\n\\p{C}\\p{Zl}\\p{Zp}]";

    @Override
    public void failed(final ResourceKey key, final IOException cause) {
        final var reasons = chain(cause).map(FillLog::describe).collect(Collectors.joining(", caused by "));
        LOG.warn(("No content for " + key + ": " + reasons).replaceAll(UNSAFE, "?"));
    }

    /** The exception and its causes, which can form a circle. */
    private static Stream<Throwable> chain(final Throwable first) {
        return Stream.iterate(first, Objects::nonNull, Throwable::getCause).limit(MAX_REASONS);
    }

    /** An exception that wraps another one often repeats its message, so that of an SQLException can be in there. */
    private static String describe(final Throwable reason) {
        final var message = reason instanceof final SQLException e ? "SQL state " + e.getSQLState()
                : String.valueOf(reason.getMessage());
        final var repeatsSql = chain(reason).skip(1).anyMatch(
                cause -> cause instanceof SQLException && message.contains(String.valueOf(cause.getMessage())));
        return "%s: %.500s".formatted(reason.getClass().getSimpleName(), repeatsSql ? "message withheld" : message);
    }
}
