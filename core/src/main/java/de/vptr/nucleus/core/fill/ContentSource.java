package de.vptr.nucleus.core.fill;

import java.io.IOException;

/** Where a fill gets a resource's content from. */
@FunctionalInterface
public interface ContentSource {

    /**
     * Requests the content. It is called at most once per {@link BlobRequest#open}, on the fill's thread, and the fill
     * closes the response.
     *
     * <p>
     * Both this call and the body need a timeout of their own for connecting and for each read: a fill checks its
     * duration only between reads, so nothing else ends one that is stuck in here. It must not call {@link CacheFills}:
     * the inner fill would wait for a place while the outer one holds one, and enough of those block each other.
     *
     * @throws FillException
     *             from {@link FillException#notFound} if the upstream answers that the content does not exist, with 404
     *             or 410
     * @throws IOException
     *             if there is no content, any other error status included. Whatever this throws, unchecked exceptions
     *             included, can reach the log and must not contain a credential
     */
    UpstreamResponse fetch() throws IOException;
}
