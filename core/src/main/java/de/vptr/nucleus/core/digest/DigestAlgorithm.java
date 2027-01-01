package de.vptr.nucleus.core.digest;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * The digest algorithms upstreams advertise, declared from weakest to strongest. MD5 and SHA-1 are corruption checks
 * only: colliding content can be crafted for both, so a match does not prove that the content is the intended one.
 */
public enum DigestAlgorithm {
    MD5("MD5", 16), SHA1("SHA-1", 20), SHA256("SHA-256", 32), SHA384("SHA-384", 48), SHA512("SHA-512", 64);

    private final String jcaName;
    private final int length;

    DigestAlgorithm(final String jcaName, final int length) {
        this.jcaName = jcaName;
        this.length = length;
    }

    /** Whether a match proves the content, rather than only the absence of corruption. */
    public boolean strong() {
        return this.compareTo(SHA256) >= 0;
    }

    /** Finds an algorithm by name, ignoring case and hyphens; empty for one this project does not know. */
    public static Optional<DigestAlgorithm> named(final String name) {
        final var label = name.replace("-", "").toLowerCase(Locale.ROOT);
        return Arrays.stream(values()).filter(algorithm -> algorithm.label().equals(label)).findFirst();
    }

    /** The name in lower case and without a hyphen, such as {@code sha256}. */
    public String label() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** The digest's size in bytes. */
    public int length() {
        return this.length;
    }

    /** A new hasher for this algorithm. */
    public MessageDigest newMessageDigest() {
        return lookUp(this.jcaName);
    }

    static MessageDigest lookUp(final String jcaName) {
        try {
            return MessageDigest.getInstance(jcaName);
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("This Java runtime lacks the digest algorithm " + jcaName, e);
        }
    }
}
