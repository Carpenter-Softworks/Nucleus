package de.vptr.nucleus.core.fill;

import java.time.Duration;
import java.util.stream.IntStream;

/**
 * Bounds on what concurrent fills may take. A count below one, or a negative duration or number of bytes, throws
 * {@link IllegalArgumentException}. The reasons given are those of the {@link #defaults}, which are estimates, not
 * measurements.
 *
 * @param fills
 *            fills running at once: each holds only a 64 KiB buffer, and the upstream link is the bottleneck
 * @param fillsPerClient
 *            fills running at once that one client triggered: half of all, because clients behind one NAT or CI runner
 *            share an address
 * @param fillsPerUpstream
 *            fills running at once from one upstream: half of all, so that a slow upstream cannot take every place
 * @param pendingRequests
 *            requests still without a first byte: each costs only a parked virtual thread
 * @param openReaders
 *            readers open at once: each holds a file descriptor beside its client's socket
 * @param admissionWait
 *            how long a fill waits for a place before it is refused, zero meaning not at all: meant to stay below the
 *            clients' own timeouts
 * @param fillDuration
 *            how long one fill may run: enough for about 9 GB at 10 Mbit/s
 * @param unwatchedBytes
 *            how much a fill may fetch while nobody reads it, counted anew after each reader: enough for most files to
 *            complete, so that a client that retries finds them
 */
public record FillLimits(int fills, int fillsPerClient, int fillsPerUpstream, int pendingRequests, int openReaders,
        Duration admissionWait, Duration fillDuration, long unwatchedBytes) {

    /** Checks the ranges. */
    public FillLimits {
        if (IntStream.of(fills, fillsPerClient, fillsPerUpstream, pendingRequests, openReaders).anyMatch(
                count -> count < 1) || admissionWait.isNegative() || fillDuration.isNegative() || unwatchedBytes < 0) {
            throw new IllegalArgumentException(
                    "Fill limits need counts of at least one, and durations and bytes that are not negative");
        }
    }

    /** The limits to use where the operator sets none. */
    public static FillLimits defaults() {
        return new FillLimits(32, 16, 16, 1024, 1024, Duration.ofSeconds(60), Duration.ofHours(2), 1L << 30);
    }
}
