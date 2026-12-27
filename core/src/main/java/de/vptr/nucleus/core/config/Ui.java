package de.vptr.nucleus.core.config;

import java.net.URI;

import de.vptr.nucleus.core.digest.Digest;

/**
 * The web UI. {@code url} is https and holds nothing but the {@code host} that the configuration file names, in lower
 * case and without {@code :443}. {@code proofSha256} is the hash of what the proxy sends once it has asked for a login,
 * never the proof itself.
 */
public record Ui(URI url, Digest proofSha256) {
}
