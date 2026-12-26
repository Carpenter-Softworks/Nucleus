package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;

/** Asking a mirror for content, and reading what its answer says about it. */
public final class MirrorContent {

    private static final Pattern IDENTITY = Pattern.compile("identity", Pattern.CASE_INSENSITIVE);

    private MirrorContent() {
    }

    /**
     * Asks the mirror, as {@link Mirrors.Mirror#get}, and returns the answer, still open, if it holds the content: a
     * 200 without a {@code Content-Encoding}. Any other answer is closed.
     *
     * @throws FillException
     *             if the mirror answers 404 or 410
     * @throws IOException
     *             for any other status but 200, for an encoded body, and if the mirror cannot be asked
     */
    public static UpstreamAnswer get(final Mirrors.Mirror mirror, final String path, final String accept,
            final long maxBytes) throws IOException {
        final var answer = mirror.get(path, accept, maxBytes);
        try {
            requireContent(mirror, answer);
            return answer;
        } catch (final IOException | RuntimeException | Error e) {
            answer.close();
            throw e;
        }
    }

    /** The content type that the answer names, empty if it names none. */
    public static Optional<String> contentType(final UpstreamAnswer answer) {
        return Optional.ofNullable(answer.headers().get("content-type"));
    }

    /** Whether the body has a {@code Content-Encoding} other than {@code identity}. */
    public static boolean isCompressed(final UpstreamAnswer answer) {
        return !IDENTITY.matcher(answer.headers().getOrDefault("content-encoding", "identity")).matches();
    }

    private static void requireContent(final Mirrors.Mirror mirror, final UpstreamAnswer answer) throws IOException {
        final var status = answer.status();
        final var failure = mirror.host() + ": status " + status;
        if (status == 404 || status == 410) {
            throw mirror.first() ? FillException.notFound(failure) : FillException.notFoundAtFallback(failure);
        }
        if (status != 200) {
            throw new IOException(failure);
        }
        if (isCompressed(answer)) {
            throw new IOException(failure + " with a Content-Encoding, although none was asked for");
        }
    }
}
