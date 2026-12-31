package de.vptr.nucleus.app.fill;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipException;

import javax.xml.stream.XMLStreamException;

import org.jboss.logging.Logger;

import com.fasterxml.jackson.core.JacksonException;

import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.fill.ContentSource;
import de.vptr.nucleus.core.fill.FillListener;
import de.vptr.nucleus.core.p2.P2Repository;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.store.DeniedException;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.FetchDeniedException;
import de.vptr.nucleus.core.upstream.RefusalListener;

/**
 * Logs each failure at WARN as one line of bounded length: the chain of reasons, without a stack trace, and then the
 * resource, without the hash of its upstream's login. That comes last because a client chose its path, which could
 * otherwise pass for a reason or push the real one back. Control and formatting characters are replaced, so that
 * nothing in it breaks the line. A refused request has a line of its own form.
 *
 * <p>
 * Messages are shortened, and some are left out. Of an {@link SQLException} only the SQL state is logged, because a
 * database driver's message can name the user. A {@link RuntimeException} is a defect, and nobody keeps its message
 * free of secrets, so its place in the code is logged instead. A parsing library's message can quote the document. The
 * causes of all of them are held back as well, since they tend to say the same. {@link ContentSource#fetch} has to keep
 * credentials out of all other messages.
 *
 * <p>
 * The line for a refresh that ended in the stored copy starts with "Refresh failed", or with "Security event, refresh
 * refused" if the failure without a copy would be a security event. The one for a missing or wrong digest or a refused
 * URL starts with "Security event", and so does the one for stored content that is gone upstream, and the one for a
 * refused address or certificate, which ends with the host instead of a resource. A {@link RefusedDocumentException} of
 * the parse package is a security event too. It is quoted, since its text is fixed and holds nothing from the document.
 * Other refused content is no security event.
 *
 * <p>
 * A request that a deny rule refused is a security event too. Clients can ask again and again, so it is logged for the
 * first failure of a repository and rule, and after that at most once an hour.
 *
 * <p>
 * Content that a later mirror sent can be older than what it replaces. It is no security event. The line is written the
 * first time for a repository and host, and after that at most once an hour.
 *
 * <p>
 * What was left out of a rewritten document is no security event either. The line is written the first time for a
 * repository and text, and after that at most once an hour. The texts name hosts that documents of an upstream chose,
 * so no more than 1000 of them are remembered for each repository: while that many of one repository were logged within
 * the last hour, no other one of it is logged.
 */
public final class FillLog implements FillListener, RefusalListener, P2Repository.LeftOutListener {

    private static final Logger LOG = Logger.getLogger(FillLog.class);
    private static final int MAX_REASONS = 10;
    /** CR and LF are in {@code \p{C}} too, but find-sec-bugs looks for them by name. */
    private static final String UNSAFE = "[\r\n\\p{C}\\p{Zl}\\p{Zp}]";
    private static final String OWN_CODE = "de.vptr.nucleus.";
    /** The hash in {@code Mirrors.identity()}. A weak password could be found with it. */
    private static final String IDENTITY_HASH = "#[0-9a-f]{32}";
    private static final long HOUR = Duration.ofHours(1).toNanos();
    private static final int MAX_LEFT_OUT = 1000;

    private final LongSupplier nanoClock;
    /**
     * When a line that is limited to one an hour was last logged: a denial by repository and rule, a later mirror by
     * repository, a marker and host. Only configured rules and configured mirrors' hosts get in, which bounds it.
     */
    private final ConcurrentMap<List<String>, Long> lastLogged = new ConcurrentHashMap<>();

    /**
     * When the line on a repository and a text that was left out was logged, within the last hour. Apart from
     * {@link #lastLogged}, so that neither its bound nor its clean-up touches that. Guarded by itself.
     */
    private final Map<List<String>, Long> leftOutLogged = new HashMap<>();

    /** Logs to the class's logger. */
    public FillLog() {
        this(System::nanoTime);
    }

    FillLog(final LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    @Override
    public void failed(final ResourceKey key, final IOException cause) {
        final var denial =
                chain(cause).filter(DeniedException.class::isInstance).map(DeniedException.class::cast).findFirst();
        if (denial.isPresent() && !this.isDue(List.of(key.repository(), denial.get().rule()))) {
            return;
        }
        warn(isSecurityEvent(cause) ? "Security event, no content" : "No content", cause, key);
    }

    @Override
    public void stale(final ResourceKey key, final Instant fetchedAt, final IOException cause) {
        final var event = isSecurityEvent(cause) ? "Security event, refresh refused" : "Refresh failed";
        warn(event + ", serving the copy of " + fetchedAt, cause, key);
    }

    @Override
    public void gone(final ResourceKey key, final boolean kept, final IOException cause) {
        warn("Security event, removed upstream, copy " + (kept ? "kept" : "dropped"), cause, key);
    }

    @Override
    public void fromLaterMirror(final ResourceKey key, final String host) {
        // Three parts, so that it never equals a denial's two.
        if (this.isDue(List.of(key.repository(), "mirror", host))) {
            warn("Later mirror answered, its content can be older: " + host + "; for " + key);
        }
    }

    @Override
    public void leftOut(final ResourceKey document, final String what) {
        if (this.isNewLeftOut(List.of(document.repository(), what))) {
            warn("Left out of a document: %.500s; for %s".formatted(what, document));
        }
    }

    @Override
    public void refused(final String host, final IOException cause) {
        final var reasons = chain(cause).map(Throwable::toString).collect(Collectors.joining(", caused by "));
        warn("Security event, no connection: %.2000s; for %s".formatted(reasons, host));
    }

    /**
     * A request that may not read what it asks for.
     *
     * @param target
     *            the repository's name, a host with {@code /v2/}, or "the UI"
     * @param reason
     *            must hold nothing that the client sent
     */
    public void accessRefused(final String target, final String address, final String reason) {
        warn("Refused a request for %s from %s: %s".formatted(target, address, reason));
    }

    /** Whether something in the chain is a refusal that an operator has to look at. */
    private static boolean isSecurityEvent(final IOException cause) {
        return chain(cause)
                .anyMatch(reason -> reason instanceof DeniedException || reason instanceof UntrustedContentException
                        || reason instanceof FetchDeniedException || reason instanceof RefusedDocumentException);
    }

    /** Whether a line of this kind is to be logged now, which counts as logging it. */
    private boolean isDue(final List<String> kind) {
        final var now = this.nanoClock.getAsLong();
        final var due = new AtomicBoolean();
        this.lastLogged.compute(kind, (_, last) -> {
            // Not one ternary, which would unbox the last time and box it again.
            if (last == null || now - last >= HOUR) {
                due.set(true);
                return now;
            }
            return last;
        });
        return due.get();
    }

    /** Whether its repository, the first part, has room for this one and it was not logged within the last hour. */
    private boolean isNewLeftOut(final List<String> kind) {
        final var now = this.nanoClock.getAsLong();
        synchronized (this.leftOutLogged) {
            this.leftOutLogged.values().removeIf(last -> now - last >= HOUR);
            return this.leftOutLogged.keySet().stream().filter(other -> other.getFirst().equals(kind.getFirst()))
                    .count() < MAX_LEFT_OUT && this.leftOutLogged.putIfAbsent(kind, now) == null;
        }
    }

    private static void warn(final String event, final IOException cause, final ResourceKey key) {
        final var chain = chain(cause).toList();
        final var quotable = chain.stream().takeWhile(reason -> !isHeldBack(reason)).count();
        final var reasons = IntStream.range(0, chain.size()).mapToObj(i -> describe(chain.get(i), i < quotable))
                .collect(Collectors.joining(", caused by "));
        warn(event + ": " + reasons + "; for " + key);
    }

    private static void warn(final String line) {
        LOG.warn(line.replaceAll(IDENTITY_HASH, "").replaceAll(UNSAFE, "?"));
    }

    /** The exception and its causes, which can form a circle. */
    private static Stream<Throwable> chain(final Throwable first) {
        return Stream.iterate(first, Objects::nonNull, Throwable::getCause).limit(MAX_REASONS);
    }

    private static boolean isHeldBack(final Throwable reason) {
        return reason instanceof SQLException || reason instanceof RuntimeException
                || reason instanceof JacksonException || reason instanceof XMLStreamException
                || reason instanceof ZipException;
    }

    private static String describe(final Throwable reason, final boolean quotable) {
        return reason.getClass().getSimpleName() + switch (reason) {
            case final SQLException e -> ": SQL state " + e.getSQLState();
            case final RuntimeException e -> place(e);
            default ->
                quotable && !repeatsHeldBack(reason) ? ": %.500s".formatted(reason.getMessage()) : ": message withheld";
        };
    }

    /**
     * An exception that wraps another one often repeats its message, so one that is held back can be in there. Only a
     * complete repeat is noticed.
     */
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
