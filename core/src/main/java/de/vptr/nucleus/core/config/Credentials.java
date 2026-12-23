package de.vptr.nucleus.core.config;

/** What nucleus logs in to an upstream with. */
public record Credentials(String username, Secret password) {
}
