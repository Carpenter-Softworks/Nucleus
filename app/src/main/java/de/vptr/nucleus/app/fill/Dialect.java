package de.vptr.nucleus.app.fill;

import java.util.Map;
import java.util.Optional;

import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.core.digest.Digest;

/** What a format adds to the answers of {@link FillResponder}. */
public interface Dialect {

    /**
     * Header fields for a 200, 206 or 304, as the headers of {@code send} are. The digest is the SHA-256 that nucleus
     * computed, and is there once the content is stored.
     */
    Map<String, String> headers(Optional<Digest> sha256);

    /** The JSON text of a refusal with this status, or empty for a refusal without a body. */
    Optional<String> refusal(Status status);
}
