package de.vptr.nucleus.core.digest;

import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A digest value. The hex form is accepted in either case and kept in lower case, so equal digests are equal records. A
 * value that is not hex, or not of the algorithm's length, throws {@link IllegalArgumentException}.
 */
public record Digest(DigestAlgorithm algorithm, String hex) {

    /** One token of an SRI string: the algorithm, its base64 value, and options, which are dropped. */
    private static final Pattern SRI_TOKEN = Pattern.compile("([^\\s?-]*)-?([^\\s?]*)\\S*");

    /** Normalizes and checks the hex form. */
    public Digest {
        final var value = HexFormat.of().parseHex(hex);
        if (value.length != algorithm.length()) {
            throw new IllegalArgumentException(
                    "A %s digest has %d bytes, not %d".formatted(algorithm.label(), algorithm.length(), value.length));
        }
        hex = HexFormat.of().formatHex(value);
    }

    /** Wraps a raw digest value, which must have the algorithm's length. */
    public static Digest ofBytes(final DigestAlgorithm algorithm, final byte[] value) {
        return new Digest(algorithm, HexFormat.of().formatHex(value));
    }

    /** The SHA-256 digest of the content. */
    public static Digest sha256Of(final byte[] content) {
        return ofBytes(DigestAlgorithm.SHA256, DigestAlgorithm.SHA256.newMessageDigest().digest(content));
    }

    /**
     * Parses a Subresource Integrity string, such as npm's {@code integrity}. As that specification asks, only the
     * strongest known algorithm counts and content may match any of its values, so the result holds one algorithm.
     * Unknown algorithms are skipped: a string with no other gives an empty set, which verifies nothing.
     *
     * @throws IllegalArgumentException
     *             if the value of a known algorithm is not base64 or has the wrong length
     */
    public static Set<Digest> parseSri(final String integrity) {
        final var digests = SRI_TOKEN.matcher(integrity).results()
                .flatMap(token -> DigestAlgorithm.named(token.group(1))
                        .map(algorithm -> ofBytes(algorithm, Base64.getDecoder().decode(token.group(2)))).stream())
                .collect(Collectors.groupingBy(Digest::algorithm, TreeMap::new, Collectors.toUnmodifiableSet()));
        return digests.isEmpty() ? Set.of() : digests.lastEntry().getValue();
    }

    /**
     * Reads the text of a checksum file, such as Maven's {@code .sha1}: the hex value in either case, alone or followed
     * by white space and anything, such as a file name. White space may come first, and so may a prefix on the value's
     * line that ends in {@code =} and holds no {@code <}, such as {@code SHA1(a.jar)= }. Empty for any other text, a
     * value of another length included.
     */
    public static Optional<Digest> parseChecksumFile(final DigestAlgorithm algorithm, final String text) {
        // No "<" in a prefix, or an attribute of a tag would do.
        // Linear: the lazy "??" tries the text without a prefix first. With one, "[^\r\n<]*" steps back over one line
        // once, and what follows each "=" is a run of blanks of its own and at most the hex run, of a bounded length.
        final var matcher =
                Pattern.compile("\\s*+(?:[^\\r\\n<]*=[ \\t]*+)??([0-9a-fA-F]{" + 2 * algorithm.length() + "})(?!\\S)")
                        .matcher(text);
        return matcher.lookingAt() ? Optional.of(new Digest(algorithm, matcher.group(1))) : Optional.empty();
    }

    /** The form {@code sha256:<hex>}. */
    @Override
    public String toString() {
        return this.algorithm.label() + ":" + this.hex;
    }
}
