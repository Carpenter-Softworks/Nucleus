package de.vptr.nucleus.core.upstream;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;

/**
 * An upstream's answer. Closing it drops the unread rest of the body, along with its connection; a body that was read
 * to its end leaves the connection for the next request.
 *
 * @param headers
 *            by name in lower case, repeated values joined by {@code ", "}, without {@code Set-Cookie}
 * @param length
 *            the length of the body, empty for a chunked one
 * @param body
 *            of a 200, and empty for every other status, whatever the headers say. It fails with a
 *            {@link BrokenBodyException} if it stalls, is cut off or takes too long, with a
 *            {@code RefusedContentException} if it grows beyond the limit, and with an {@code InterruptedIOException}
 *            if an interrupt of the reading thread ended the read
 * @param fromOrigin
 *            whether the upstream's own host sent it, without a request elsewhere on the way
 * @param url
 *            of the request that this answer came from, after every redirect: what a relative link in the body is
 *            resolved against. It can hold a signed query, so it goes into no message and no log
 */
public record UpstreamAnswer(int status, Map<String, String> headers, OptionalLong length, InputStream body,
        boolean fromOrigin, URI url) implements Closeable {

    private static final Pattern IDENTITY = Pattern.compile("identity", Pattern.CASE_INSENSITIVE);

    /** Copies the headers. */
    public UpstreamAnswer {
        headers = Map.copyOf(headers);
    }

    /** Whether it has a {@code Content-Encoding} other than {@code identity}. */
    public boolean compressed() {
        return !IDENTITY.matcher(this.headers.getOrDefault("content-encoding", "identity")).matches();
    }

    /** The {@code Content-Type} that the upstream gave, if any. */
    public Optional<String> contentType() {
        return Optional.ofNullable(this.headers.get("content-type"));
    }

    /** Closes the body. */
    @Override
    public void close() throws IOException {
        this.body.close();
    }
}
