package de.vptr.nucleus.core.fill;

import java.util.Optional;

import de.vptr.nucleus.core.digest.Digest;

/**
 * What a client can be told about content before it has it.
 *
 * @param length
 *            the length of the complete content: as long as it is not verified, what the upstream declared
 * @param contentType
 *            the media type that the upstream gave, if it is usable. It is never verified, whether there is a digest or
 *            not
 * @param sha256
 *            the content's digest, present exactly if the content is {@linkplain CacheFills verified}
 */
public record Description(long length, Optional<String> contentType, Optional<Digest> sha256) {
}
