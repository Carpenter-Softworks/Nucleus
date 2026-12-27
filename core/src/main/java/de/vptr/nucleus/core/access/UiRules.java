package de.vptr.nucleus.core.access;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.Digest;

/**
 * Decides whether a request may see the UI: only with the proof that the proxy sends once it has asked for a login.
 */
public final class UiRules {

    private static final int FORBIDDEN = 403;
    private static final Pattern PROOF = Pattern.compile("nucleus_ui_[0-9a-f]{64}");
    private static final Refusal NOT_ONE = refusal("no single proof header");
    private static final Refusal ANOTHER_FORM = refusal("a proof of another form");
    private static final Refusal UNKNOWN = refusal("an unknown proof");

    private final Optional<Digest> proofSha256;

    /** Knows the proof by this hash. Without one, nothing matches. */
    public UiRules(final Optional<Digest> proofSha256) {
        this.proofSha256 = proofSha256;
    }

    /**
     * Checks one request.
     *
     * @param proofHeaders
     *            the values of the request's proof fields
     */
    public UiAccess check(final List<String> proofHeaders) {
        if (proofHeaders.size() != 1) {
            return NOT_ONE;
        }
        final var proof = proofHeaders.getFirst();
        // As with a token: a value that somebody chose does not work, even if its hash is in the file.
        if (!PROOF.matcher(proof).matches()) {
            return ANOTHER_FORM;
        }
        final var sha256 = Digest.sha256Of(proof.getBytes(StandardCharsets.ISO_8859_1));
        return this.proofSha256.filter(known -> AccessRules.isSame(sha256, known)).isPresent() ? new UiPass() : UNKNOWN;
    }

    private static Refusal refusal(final String reason) {
        return new Refusal(FORBIDDEN, Optional.of(reason));
    }
}
