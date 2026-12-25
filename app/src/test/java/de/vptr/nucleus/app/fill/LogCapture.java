package de.vptr.nucleus.app.fill;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.jboss.logmanager.LogContext;
import org.jboss.logmanager.formatters.PatternFormatter;

/**
 * Collects what anyone logs at WARN or above, or from another level on, while this is open, as it would be written,
 * stack traces included.
 */
public final class LogCapture extends Handler implements AutoCloseable {

    private final List<String> entries = new CopyOnWriteArrayList<>();

    /** Starts collecting what is at WARN or above. */
    public LogCapture() {
        this(Level.WARNING);
    }

    /** Starts collecting what is at this level or above. */
    public LogCapture(final Level from) {
        super();
        this.setFormatter(new PatternFormatter("%p %s%e"));
        this.setLevel(from);
        LogContext.getLogContext().getLogger("").addHandler(this);
    }

    public List<String> entries() {
        return this.entries;
    }

    @Override
    public void publish(final LogRecord entry) {
        if (this.isLoggable(entry)) {
            this.entries.add(this.getFormatter().format(entry));
        }
    }

    @Override
    public void flush() {
        // Nothing is buffered.
    }

    @Override
    public void close() {
        LogContext.getLogContext().getLogger("").removeHandler(this);
    }
}
