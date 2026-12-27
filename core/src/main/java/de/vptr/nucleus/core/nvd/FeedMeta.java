package de.vptr.nucleus.core.nvd;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/**
 * What the {@code .meta} of a feed says about it.
 *
 * @param lastModified
 *            the date of the feed
 * @param gzSize
 *            the length of the packed feed
 * @param sha256
 *            of the unpacked JSON, not of the packed feed
 */
public record FeedMeta(Instant lastModified, long gzSize, Digest sha256) {

    private static final String DATE = "lastModifiedDate";
    private static final String SIZE = "gzSize";
    private static final String HASH = "sha256";
    private static final Set<String> READ = Set.of(DATE, SIZE, HASH);
    /** At most 18 digits, so that every value fits a long. */
    private static final Pattern DECIMAL = Pattern.compile("[0-9]{1,18}");
    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]{64}");

    /**
     * Reads a {@code .meta}: lines of {@code key:value}, ended by LF or CRLF, empty ones skipped. The date with its
     * offset, the packed size and the hash must each be there once; other keys are ignored. Empty for any other
     * content.
     */
    public static Optional<FeedMeta> parse(final byte[] content) {
        final var values = new HashMap<String, String>();
        for (final var line : new String(content, ISO_8859_1).split("\r?\n", -1)) {
            if (line.isEmpty()) {
                continue;
            }
            // The first colon: a date has more of them.
            final var colon = line.indexOf(':');
            if (colon < 0) {
                return Optional.empty();
            }
            final var key = line.substring(0, colon);
            if (READ.contains(key) && values.put(key, line.substring(colon + 1)) != null) {
                return Optional.empty();
            }
        }
        // A missing value is the empty one, which is never well formed.
        final var size = values.getOrDefault(SIZE, "");
        final var hash = values.getOrDefault(HASH, "");
        if (!DECIMAL.matcher(size).matches() || !HEX.matcher(hash).matches()) {
            return Optional.empty();
        }
        try {
            final var date = OffsetDateTime.parse(values.getOrDefault(DATE, "")).toInstant();
            return Optional.of(new FeedMeta(date, Long.parseLong(size), new Digest(DigestAlgorithm.SHA256, hash)));
        } catch (final DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
