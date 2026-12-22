package de.vptr.nucleus.core.store;

import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

/**
 * Identifies a cached resource. A key with a blank part, a control character, an unpaired surrogate or more than 2000
 * UTF-8 bytes in total throws {@link IllegalArgumentException}: PostgreSQL limits the size of an index entry, and
 * unpaired surrogates all encode to the same byte, so different keys would become one.
 *
 * @param repository
 *            the repository's name
 * @param upstream
 *            the identity of the repository's first upstream, whichever mirror served the content: a repository's
 *            upstreams are ordered mirrors of the same content, so adding one invalidates nothing. It is stored and
 *            logged, so it must not contain a credential
 * @param path
 *            the resource's path within the repository
 */
public record ResourceKey(String repository, String upstream, String path) {

    private static final int MAX_BYTES = 2000;

    /** Checks the parts. */
    public ResourceKey {
        final var joined = repository + upstream + path;
        if (Stream.of(repository, upstream, path)
                .anyMatch(part -> part.isBlank() || !StandardCharsets.UTF_8.newEncoder().canEncode(part))
                || joined.chars().anyMatch(Character::isISOControl)
                || joined.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IllegalArgumentException(
                    "A resource key needs three non-blank parts of valid text without control"
                            + " characters, of at most " + MAX_BYTES + " UTF-8 bytes in total");
        }
    }
}
