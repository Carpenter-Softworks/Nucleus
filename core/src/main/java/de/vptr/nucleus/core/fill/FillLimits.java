package de.vptr.nucleus.core.fill;

import java.time.Duration;
import java.util.stream.IntStream;

import de.vptr.nucleus.core.config.Downloads;

/**
 * Bounds on what concurrent fills may take. A count below one, or a negative duration or number of bytes, throws
 * {@link IllegalArgumentException}. The reasons given are those of the limits {@link #of} the
 * {@link Downloads#DEFAULTS}, which are estimates, not measurements.
 *
 * @param fills
 *            fills running at once: each holds a 64 KiB buffer, an open file and at least a thread and a connection to
 *            the upstream, a Maven fill up to three of each of these two while it asks for checksum files, the fill of
 *            an NVD feed a second such buffer and an inflater to unpack it, that of a p2 document an XML reader, an
 *            inflater and a deflater. A fill of Maven's metadata, of an image's manifest or of apt's {@code InRelease}
 *            holds the document as well, up to 1 MiB, that of an image's JSON blob one value of it, up to 16 MiB. A
 *            fill of the HTML page of a PyPI project holds that page, up to 16 MiB, and up to three times that while it
 *            is built, more if the index sends very long texts. One that reads the page of a PyPI project, for itself
 *            or for a file, holds up to 16 MiB more, until it has read it. The upstream link is the bottleneck
 * @param fillsPerClient
 *            fills running at once that one client triggered, its share: half of an upstream's share, so that one
 *            client does not take every place there
 * @param fillsPerClientWhenIdle
 *            a client goes beyond its share only while fewer than this many fills run in all; no higher than the share,
 *            it has no effect. The default lies below an upstream's share, so that a place beyond the share is never
 *            the last one there
 * @param fillsPerUpstream
 *            fills running at once from one upstream: half of all, so that one repository's slow upstream cannot take
 *            every place
 * @param pendingRequests
 *            requests still without a first byte or their description, not counting those still searching the index:
 *            each costs only a parked virtual thread. No client has a share of its own
 * @param openReaders
 *            readers open at once: each holds a file descriptor beside its client's socket. No client has a share of
 *            its own
 * @param admissionWait
 *            how long a fill waits for a place before it is refused, zero meaning not at all: below the 15 s that pip
 *            waits, so that the client gets an answer
 * @param fillDuration
 *            how long one fill may run: enough for about 9 GB at 10 Mbit/s
 * @param unwatchedBytes
 *            how much a fill may fetch while nobody waits for it or reads it, or the stale copy in its place, counted
 *            anew whenever a request gets a reader: enough for most files to complete, so that a client that retries
 *            finds them. A fill that only descriptions were wanted of gets nothing of it, unless one of them found a
 *            stale copy
 * @param refreshWait
 *            how long after a fill started a request for stale content waits for it before it gets the stored copy,
 *            zero meaning not at all: well below the 15 s that pip waits
 */
public record FillLimits(int fills, int fillsPerClient, int fillsPerClientWhenIdle, int fillsPerUpstream,
        int pendingRequests, int openReaders, Duration admissionWait, Duration fillDuration, long unwatchedBytes,
        Duration refreshWait) {

    /** Checks the ranges. */
    public FillLimits {
        if (IntStream.of(fills, fillsPerClient, fillsPerClientWhenIdle, fillsPerUpstream, pendingRequests, openReaders)
                .anyMatch(count -> count < 1) || admissionWait.isNegative() || fillDuration.isNegative()
                || unwatchedBytes < 0 || refreshWait.isNegative()) {
            throw new IllegalArgumentException(
                    "Fill limits need counts of at least one, and durations and bytes that are not negative");
        }
    }

    /** The limits with these places for downloads. */
    public static FillLimits of(final Downloads downloads) {
        return new FillLimits(downloads.total(), downloads.perClient(), downloads.perClientWhenIdle(),
                downloads.perUpstream(), 1024, 1024, Duration.ofSeconds(10), Duration.ofHours(2), 1L << 30,
                Duration.ofSeconds(5));
    }
}
