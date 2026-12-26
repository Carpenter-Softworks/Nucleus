package de.vptr.nucleus.core.upstream;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.OptionalLong;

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
 *            {@link BrokenBodyException} if it stalls, is cut off or takes too long, with a plain {@link IOException}
 *            if it grows beyond the limit, and with an {@code InterruptedIOException} if an interrupt of the reading
 *            thread ended the read
 */
public record UpstreamAnswer(int status, Map<String, String> headers, OptionalLong length, InputStream body)
        implements Closeable {

    /** Copies the headers. */
    public UpstreamAnswer {
        headers = Map.copyOf(headers);
    }

    /** Closes the body. */
    @Override
    public void close() throws IOException {
        this.body.close();
    }
}
