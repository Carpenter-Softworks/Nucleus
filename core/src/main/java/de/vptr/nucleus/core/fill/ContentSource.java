package de.vptr.nucleus.core.fill;

import java.io.IOException;

import de.vptr.nucleus.core.digest.RefusedContentException;

/** Where a fill gets a resource's content from. */
@FunctionalInterface
public interface ContentSource {

    /**
     * Requests the content. It is called at most twice per {@link BlobRequest}, the second time if the file that the
     * request was to get was evicted before it could open it. Nothing of the client's request but the resource may
     * decide what this asks for: every client gets the outcome, and a 404 can end the stored copy for all of them. Each
     * call is on a fill's thread, and the fill closes the response, without having read the body if nothing but a
     * {@linkplain BlobRequest#describe description} was asked of a content that is not stored and that it declares to
     * be longer than 64 KiB. Only an answer with status 200 is content: a 206 carries a part of a file, which must
     * never be stored as the file. The body is in the form clients get, without a {@code Content-Encoding}.
     *
     * <p>
     * Both this call and the body need a timeout of their own for connecting and for each read: a fill checks its
     * duration only between reads. Both must also end soon after an interrupt of the fill's thread, together with every
     * thread they started, and with none of the three exceptions that let a stale copy stand in: nucleus ended the
     * download then, not the upstream. This must not call {@link CacheFills}: the inner fill would wait for a place
     * while the outer one holds one, and enough of those block each other.
     *
     * @throws FillException
     *             if an upstream answers that the content does not exist, with 404 or 410: from
     *             {@link FillException#notFound} for the first mirror, from {@link FillException#notFoundAtFallback}
     *             for a later one, or where nothing is to be remembered of the answer
     * @throws IOException
     *             if there is no content, any other status but 200 included, whose message names the status. Where
     *             content can change, what came with a 200 and is not served is refused with a
     *             {@link RefusedContentException} or a subtype of it. That, an {@code UpstreamUnavailableException} and
     *             a {@code BrokenBodyException} are passed on unwrapped, since their type is what lets a stale copy
     *             stand in (ADR-23). Whatever this throws, unchecked exceptions included, can reach the log and must
     *             not contain a credential
     */
    UpstreamResponse fetch() throws IOException;
}
