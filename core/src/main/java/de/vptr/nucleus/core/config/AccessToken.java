package de.vptr.nucleus.core.config;

import java.time.LocalDate;

import de.vptr.nucleus.core.digest.Digest;

/**
 * A token that clients read with, as the configuration file names it. It holds the token's hash, never the token.
 * {@code expires} is the last day it works, in UTC.
 */
public record AccessToken(String name, Digest sha256, LocalDate expires) {
}
