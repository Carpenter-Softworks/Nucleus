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
 *            the content. Each read must time out, see {@link ContentSource#fetch}. A read or the first {@code close}
 *            that throws refuses the content, so a body may do checks of its own. It is closed more than once: later
 *            closes come after the publication and must have no effect, as {@link Closeable} demands. Without a
 *            declared length, the body itself must throw when its connection is cut off: nothing here can tell, and
 *            without a digest the shortened content would be published. Whatever it throws, unchecked exceptions
 *            included, can reach the log and must not contain a credential
 * @param length
 *            the length the upstream declared, which the body must have exactly; one below zero is refused. With a
 *            length, readers get the content while it arrives. Leaving it out makes every reader wait until all of the
 *            content is {@linkplain CacheFills verified}, which is the way for a format whose client does not treat a
 *            cut-off response as failed (ADR-11)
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
