package de.vptr.nucleus.core.fill;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.OptionalLong;
import java.util.Set;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Digester;

/**
 * Content on its way from an upstream.
 *
 * @param body
 *            the content. Each read must time out, see {@link Upstream#fetch}. If it throws, from a read or from
 *            {@code close}, the content is refused, so a body may do checks of its own. The log shows what it throws,
 *            which must not contain a credential. It is closed more than once
 * @param length
 *            the length the upstream declared, which the body must have exactly. With a length, readers get the content
 *            while it arrives; without one, only after all of it is verified
 * @param advertised
 *            the digests the content must match, as {@link Digester} checks them
 */
public record UpstreamResponse(InputStream body, OptionalLong length, Set<Digest> advertised) implements Closeable {

    /** Copies the digests. */
    public UpstreamResponse {
        advertised = Set.copyOf(advertised);
    }

    /** Closes the body. */
    @Override
    public void close() throws IOException {
        this.body.close();
    }
}
