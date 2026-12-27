package de.vptr.nucleus.core.config;

/**
 * What nucleus logs in to an upstream with. With {@code readsOnlyPublic} the operator declares that the login can read
 * only what everyone can, and is there for the registry's pull limit.
 */
public record Credentials(String username, Secret password, boolean readsOnlyPublic) {
}
