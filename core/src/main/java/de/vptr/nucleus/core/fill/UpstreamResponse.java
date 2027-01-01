package de.vptr.nucleus.core.fill;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Digester;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.upstream.Mirrors;
import de.vptr.nucleus.core.upstream.UpstreamAnswer;

/**
 * Content on its way from an upstream.
 *
 * @param body
 *            the content. Each read must time out, see {@link ContentSource#fetch}. A read or the first {@code close}
 *            that throws refuses the content, so a body may do checks of its own, which throw a
 *            {@code RefusedContentException}. That one and a {@code BrokenBodyException} let a stale copy stand in, so
 *            a read that an interrupt of the thread ended throws something else. It can be closed before its end, and
 *            even unread, when nobody wants it: that must neither throw nor read the rest, which could be gigabytes. It
 *            is closed more than once: later closes come after the publication and must have no effect, as
 *            {@link Closeable} demands. Without a declared length, the body itself must throw when its connection is
 *            cut off: nothing here can tell, and without a digest the shortened content would be published. Whatever it
 *            throws, unchecked exceptions included, can reach the log and must not contain a credential
 * @param length
 *            the length the upstream declared, which the body must have exactly; one below zero is refused. Content
 *            that the source rewrote needs the length and the digests of the result instead. With a length, readers get
 *            the content while it arrives, unless a stale copy can stand in for it. Leaving it out makes every reader
 *            wait until all of the content is {@linkplain CacheFills verified}, which is the way for a format whose
 *            client does not treat a cut-off response as failed (ADR-11)
 * @param contentType
 *            the media type the upstream gave, stored with the content to be sent with it. Nothing verifies it, not
 *            even a digest of the content, so a source sets the type itself where its format defines one. A type that
 *            starts with a space, is empty, longer than 255 characters or not entirely printable ASCII is dropped
 *            rather than refused
 * @param advertised
 *            the digests the content must match, as {@link Digester} checks them
 * @param laterMirror
 *            the host of the mirror that sent the content, given by a source only for content that can change and only
 *            if that mirror is not the repository's first; the log then says that a later mirror answered
 * @param embedded
 *            the SHA-256 of other content that the content carries inside itself and that clients use without asking
 *            for it, so that a deny rule for it refuses the content
 */
public record UpstreamResponse(InputStream body, OptionalLong length, Optional<String> contentType,
        Set<Digest> advertised, Optional<String> laterMirror, Optional<Digest> embedded) implements Closeable {

    /** Printable ASCII only, so that no line break reaches a response header. */
    private static final Pattern USABLE_TYPE = Pattern.compile("[!-~][ -~]{0,254}");

    /** Drops an unusable content type and copies the digests. */
    public UpstreamResponse {
        contentType = contentType.filter(type -> USABLE_TYPE.matcher(type).matches());
        advertised = Set.copyOf(advertised);
    }

    /** A response for content that embeds nothing. */
    public UpstreamResponse(final InputStream body, final OptionalLong length, final Optional<String> contentType,
            final Set<Digest> advertised, final Optional<String> laterMirror) {
        this(body, length, contentType, advertised, laterMirror, Optional.empty());
    }

    /** A response that names no later mirror, for content that embeds nothing. */
    public UpstreamResponse(final InputStream body, final OptionalLong length, final Optional<String> contentType,
            final Set<Digest> advertised) {
        this(body, length, contentType, advertised, Optional.empty());
    }

    /**
     * What an adapter checks before it hands an answer on: a 200 without a {@code Content-Encoding}.
     *
     * @throws FillException
     *             if the mirror does not have the content, that is, at a 404 or 410
     * @throws RefusedContentException
     *             at a {@code Content-Encoding} on a 200
     * @throws IOException
     *             at every other status but 200
     */
    public static void requireContent(final Mirrors.Mirror mirror, final UpstreamAnswer answer) throws IOException {
        final var status = answer.status();
        if (status == 404 || status == 410) {
            throw notFound(mirror, "status " + status);
        }
        final var failure = mirror.host() + ": status " + status;
        if (status != 200) {
            throw new IOException(failure);
        }
        if (answer.compressed()) {
            throw new RefusedContentException(failure + " with a Content-Encoding, although none was asked for");
        }
    }

    /**
     * That the mirror does not have what was asked for, which counts for more from the first mirror than from a later
     * one. The message names the mirror's host before {@code what}.
     */
    public static FillException notFound(final Mirrors.Mirror mirror, final String what) {
        final var failure = mirror.host() + ": " + what;
        return mirror.first() ? FillException.notFound(failure) : FillException.notFoundAtFallback(failure);
    }

    /** Closes the body. */
    @Override
    public void close() throws IOException {
        this.body.close();
    }
}
