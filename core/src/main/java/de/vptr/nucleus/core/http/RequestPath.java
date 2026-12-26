package de.vptr.nucleus.core.http;

import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The single spelling of a request path, from which an adapter makes its cache key and upstream path. */
public final class RequestPath {

    private static final int MAX_LENGTH = 1000;
    /**
     * The escaped slash directly after a segment that starts with {@code @}, and what precedes it in the segment. A
     * segment with another escape than that of its {@code @} does not match, so its slash stays refused.
     */
    private static final Pattern SCOPE_SLASH = Pattern.compile("(/(?:@|%40)[^/%]*+)%2[Ff]");
    /** Every escape but that of a slash, which would change what the segments are. */
    private static final Pattern ESCAPE = Pattern.compile("%(?!2[Ff])([0-9A-Fa-f]{2})");
    /**
     * A slash and then only characters that a URL holds unescaped. The parentheses come last in the class, since
     * SpotBugs takes a quantifier sign after them for a repeated group and reports a ReDoS.
     */
    private static final Pattern PLAIN = Pattern.compile("/[A-Za-z0-9._~!$&'*+,=:@/()-]*+");
    /** An empty, {@code .} or {@code ..} segment. */
    private static final Pattern UNCLEAR_SEGMENT = Pattern.compile("//|/\\.\\.?+(/|$)");

    private RequestPath() {
    }

    /**
     * The path with every escape decoded once, which can be put into a URL as it is. Empty if the result is longer than
     * 1000 characters, does not begin with a slash, has an empty, {@code .} or {@code ..} segment, or holds a character
     * that needs an escape or a semicolon, which would start a matrix parameter. An escaped slash is refused too,
     * except the one directly after a segment that starts with {@code @}, as npm writes a scoped package
     * ({@code @scope%2fname}), which counts as a slash. One final slash is kept.
     *
     * @param rawPath
     *            the path as the client sent it, without the query
     */
    public static Optional<String> canonical(final String rawPath) {
        // What is left of a broken escape keeps its %, which PLAIN refuses.
        final var decoded = ESCAPE.matcher(SCOPE_SLASH.matcher(rawPath).replaceAll("$1/")).replaceAll(
                escape -> Matcher.quoteReplacement(Character.toString(HexFormat.fromHexDigits(escape.group(1)))));
        return decoded.length() <= MAX_LENGTH && PLAIN.matcher(decoded).matches()
                && !UNCLEAR_SEGMENT.matcher(decoded).find() ? Optional.of(decoded) : Optional.empty();
    }
}
