package de.vptr.nucleus.core.digest;

import java.util.Comparator;
import java.util.Set;

/** How far an upstream's advertised digests vouch for content, declared from lowest to highest. */
public enum Verification {
    /** No digest of a known algorithm was advertised. */
    UNVERIFIED,
    /** Only weak digests (SHA-1, MD5) were advertised: they rule out corruption, not a crafted replacement. */
    CORRUPTION_CHECKED,
    /** At least one strong digest was advertised. */
    VERIFIED;

    /** The level content reaches once {@link Digester#verify} has accepted it against these digests. */
    public static Verification of(final Set<Digest> advertised) {
        return advertised.stream().map(digest -> digest.algorithm().strong() ? VERIFIED : CORRUPTION_CHECKED)
                .max(Comparator.naturalOrder()).orElse(UNVERIFIED);
    }
}
