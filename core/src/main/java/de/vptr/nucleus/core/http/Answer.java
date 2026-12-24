package de.vptr.nucleus.core.http;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.Digest;

/**
 * How to answer a GET or HEAD for content that exists.
 *
 * @param status
 *            200, 206, 304 or 416
 * @param offset
 *            where the part of the content to send begins
 * @param count
 *            how many bytes to send; 0 for HEAD, 304 and 416
 * @param headers
 *            the header fields to set, all named in {@link #HEADERS}
 */
public record Answer(int status, long offset, long count, Map<String, String> headers) {

    /**
     * The header fields that only this class decides, so an adapter must set none of them. {@code Last-Modified} is
     * never sent and is listed so that no adapter sends it either: {@code If-Modified-Since} is ignored, and mirrors
     * can disagree about the date of equal bytes.
     */
    public static final Set<String> HEADERS =
            Set.of("Accept-Ranges", "Content-Length", "Content-Range", "ETag", "Last-Modified");

    /**
     * One range with at least one position. A number of more than 18 digits could overflow, and does not match.
     */
    private static final Pattern RANGE = Pattern.compile("(?i:bytes)=(?!-$)(\\d{0,18})-(\\d{0,18})");

    /** Copies the header fields. */
    public Answer {
        headers = Map.copyOf(headers);
    }

    /**
     * Decides status, part and header fields. Without a digest the content is not verified: 200 with all of it,
     * whatever was asked.
     *
     * @param head
     *            whether the request is a HEAD rather than a GET
     * @param requestHeader
     *            the value of a request header by its name; the values of a repeated header joined by {@code ", "}
     * @param length
     *            the length of all of the content
     * @param sha256
     *            the digest of the content, present exactly if it is verified
     */
    public static Answer to(final boolean head, final Function<String, Optional<String>> requestHeader,
            final long length, final Optional<Digest> sha256) {
        if (sha256.isEmpty()) {
            return content(200, head, 0, length, new HashMap<>());
        }
        final var tag = "\"" + sha256.get().hex() + "\"";
        if (requestHeader.apply("If-None-Match").filter(value -> matches(value, tag)).isPresent()) {
            return new Answer(304, 0, 0, Map.of("ETag", tag));
        }
        final var headers = new HashMap<>(Map.of("ETag", tag, "Accept-Ranges", "bytes"));
        // A 416 for empty content would break older Maven clients for good.
        final var ranged = !head && length > 0 && requestHeader.apply("If-Range").map(tag::equals).orElse(true);
        return requestHeader.apply("Range").filter(range -> ranged).flatMap(range -> part(range, length, headers))
                .orElseGet(() -> content(200, head, 0, length, headers));
    }

    private static boolean matches(final String ifNoneMatch, final String tag) {
        return "*".equals(ifNoneMatch) || Arrays.stream(ifNoneMatch.split(",")).map(String::strip)
                .anyMatch(candidate -> candidate.equals(tag) || candidate.equals("W/" + tag));
    }

    /** The answer to a range, or empty if the range is to be ignored. */
    private static Optional<Answer> part(final String range, final long length, final Map<String, String> headers) {
        final var matcher = RANGE.matcher(range);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        final var first = matcher.group(1);
        final var last = matcher.group(2);
        // Without a first position, the last number counts from the end.
        final var from = first.isEmpty() ? length - Math.min(Long.parseLong(last), length) : Long.parseLong(first);
        final var to = first.isEmpty() || last.isEmpty() ? Long.MAX_VALUE : Long.parseLong(last);
        if (to < from) {
            return Optional.empty();
        }
        if (from >= length) {
            return Optional.of(new Answer(416, 0, 0, Map.of("Content-Range", "bytes */" + length)));
        }
        final var end = Math.min(to, length - 1);
        headers.put("Content-Range", "bytes %d-%d/%d".formatted(from, end, length));
        return Optional.of(content(206, false, from, end - from + 1, headers));
    }

    /** An answer that describes content: a HEAD names its length and sends none of it. */
    private static Answer content(final int status, final boolean head, final long offset, final long count,
            final Map<String, String> headers) {
        headers.put("Content-Length", Long.toString(count));
        return new Answer(status, offset, head ? 0 : count, headers);
    }
}
