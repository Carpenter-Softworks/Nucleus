package de.vptr.nucleus.core.fill;

import java.io.ByteArrayInputStream;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.Digester;
import de.vptr.nucleus.core.digest.UntrustedContentException;

/** Test content and upstreams that send it at once. */
final class Contents {

    /** How much of unpublished content is held back. Written out here because the number is part of the contract. */
    static final int HOLD_BACK = 65_536;

    private Contents() {
    }

    /** Bytes that differ from place to place, and are the same in every run. */
    static byte[] ofLength(final int length) {
        final var content = new byte[length];
        new Random(length).nextBytes(content);
        return content;
    }

    /** The same content with its last byte changed. */
    static byte[] corrupted(final byte[] content) {
        final var corrupted = content.clone();
        corrupted[content.length - 1]++;
        return corrupted;
    }

    static Digest sha256(final byte[] content) {
        final var digester = new Digester(Set.of());
        digester.update(content, 0, content.length);
        try {
            return digester.verify();
        } catch (final UntrustedContentException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Declares the length and digest of one content and sends another. */
    static ContentSource sending(final byte[] sent, final byte[] declared) {
        return () -> new UpstreamResponse(new ByteArrayInputStream(sent), OptionalLong.of(declared.length),
                Optional.empty(), Set.of(sha256(declared)));
    }
}
