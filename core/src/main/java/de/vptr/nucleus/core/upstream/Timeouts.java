package de.vptr.nucleus.core.upstream;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.apache.hc.client5.http.classic.methods.HttpGet;

/**
 * The time limits of a client.
 *
 * @param connect
 *            for each address, and for each read of the TLS handshake
 * @param read
 *            for each read of an answer
 * @param answer
 *            for everything up to the head of the final answer, redirects included; and again for all of a body for
 *            which at most 64 KiB are allowed
 * @param body
 *            for all of a body for which more is allowed
 */
record Timeouts(Duration connect, Duration read, Duration answer, Duration body) {

    /** The limits in use, beside the one for the body. */
    static Timeouts withBody(final Duration body) {
        return new Timeouts(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(60), body);
    }

    /**
     * Cancels the request when the time is up, unless the result is cancelled before. This runs on a platform thread,
     * so it also ends a request whose virtual thread never pauses, because its server sends without end.
     */
    static CompletableFuture<Void> cancelAfter(final Duration time, final HttpGet request) {
        final var timer = new CompletableFuture<Void>();
        final var _ = timer.thenRun(request::cancel);
        return timer.completeOnTimeout(null, time.toNanos(), TimeUnit.NANOSECONDS);
    }
}
