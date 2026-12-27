package de.vptr.nucleus.core.upstream;

import java.time.Instant;
import java.util.Optional;

/**
 * What the requests of clients showed of one mirror since the start. Nothing asks a mirror for this, and a body that
 * breaks off is not noticed here.
 *
 * @param host
 *            as {@link Mirrors.Mirror#host}
 * @param answeredAt
 *            when a request to the mirror last got an answer, whatever its status; a failure is no answer, so neither
 *            is a status that lets the next mirror be asked
 * @param lastFailure
 *            the last request to the mirror that failed, of whatever kind, which a later answer does not remove. A
 *            mirror with neither this nor an answer was never asked
 */
public record MirrorHealth(String host, Optional<Instant> answeredAt, Optional<Failure> lastFailure) {

    /**
     * The last request to the mirror that failed, of whatever kind, which a later answer does not remove.
     *
     * @param reason
     *            the message of the exception, which names hosts and nothing else of a URL, or without one the name of
     *            its class
     */
    public record Failure(Instant at, String reason) {
    }
}
