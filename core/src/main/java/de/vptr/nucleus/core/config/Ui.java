package de.vptr.nucleus.core.config;

import de.vptr.nucleus.core.digest.Digest;

/**
 * The web UI, as the configuration file names it. {@code host} is a host or {@code host:port} in lower case, without
 * {@code :443}. {@code proofSha256} is the hash of what the proxy sends once it has asked for a login, never the proof
 * itself.
 */
public record Ui(String host, Digest proofSha256) {
}
