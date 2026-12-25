package de.vptr.nucleus.core.store;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Identifies a cached resource. A key with a blank part, a control character, an unpaired surrogate or more than 2000
 * UTF-8 bytes in total throws {@link IllegalArgumentException}: PostgreSQL limits the size of an index entry, and
 * unpaired surrogates all encode to the same byte, so different keys would become one. So does a path with a leading
 * slash, an empty segment or a segment {@code .} or {@code ..}: deny rules go by the path, which must not have a second
 * spelling of that kind. One trailing slash is allowed.
 *
 * @param repository
 *            the repository's name
 * @param upstream
 *            the identity the content is cached under, whichever mirror served it: {@code Mirrors.identity()}. It
 *            changes with the first mirror's URL or login, which ends the mapping but not the first-use history. It is
 *            stored and logged, so it must not contain a credential
 * @param path
 *            the resource's canonical path within the repository, never a URL from the upstream's metadata: each
 *            spelling has a first-use history of its own, and deny rules go by it
 */
public record ResourceKey(String repository, String upstream, String path) {

    private static final int MAX_BYTES = 2000;
    /** An empty, {@code .} or {@code ..} segment; the empty one after a trailing slash does not count. */
    private static final Pattern BAD_SEGMENT = Pattern.compile("(^|/)(\\.{0,2}/|\\.{1,2}\\z)");

    /** Checks the parts. */
    public ResourceKey {
        final var joined = repository + upstream + path;
        if (Stream.of(repository, upstream, path)
                .anyMatch(part -> part.isBlank() || !StandardCharsets.UTF_8.newEncoder().canEncode(part))
                || joined.chars().anyMatch(Character::isISOControl)
                || joined.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES || BAD_SEGMENT.matcher(path).find()) {
            throw new IllegalArgumentException(
                    "A resource key needs three non-blank parts of valid text without control"
                            + " characters, of at most " + MAX_BYTES + " UTF-8 bytes in total, and a path without a"
                            + " leading slash or an empty, \".\" or \"..\" segment");
        }
    }
}
