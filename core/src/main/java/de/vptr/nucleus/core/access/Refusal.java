package de.vptr.nucleus.core.access;

import java.util.Optional;

/**
 * That a request may not read the repository, pass the {@code /v2/} of a registry or see the UI. {@code status} is the
 * HTTP status to answer with. {@code reason} is for the log, not for the client, and holds nothing that the client
 * sent.
 */
public record Refusal(int status, Optional<String> reason) implements Access, UiAccess {
}
