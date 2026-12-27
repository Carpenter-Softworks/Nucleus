package de.vptr.nucleus.core.upstream;

import java.time.Instant;
import java.util.Optional;

/**
 * What the requests of clients showed of one mirror since the start. Nothing asks a mirror for this. A request counts
 * once the mirror's answer began or the request failed, so what goes wrong with a body is not noticed here. A token
 * that a registry asked for belongs to the request: if none comes, for whatever reason, the request failed.
 *
 * @param host
 *            as {@link Mirrors.Mirror#host}
 * @param answeredAt
 *            when a request to the mirror last got an answer, a refused login and a missing file included; a failure is
 *            no answer, so neither is a status that lets the next mirror be asked
 * @param lastFailure
 *            the last request to the mirror that failed, of whatever kind, which a later answer does not remove
 */
public record MirrorHealth(String host, Optional<Instant> answeredAt, Optional<Failure> lastFailure) {

    /**
     * The last request to the mirror that failed, of whatever kind, which a later answer does not remove.
     *
     * @param reason
     *            the start of the exception's message, which names hosts and nothing else of a URL
     */
    public record Failure(Instant at, String reason) {
    }
}
