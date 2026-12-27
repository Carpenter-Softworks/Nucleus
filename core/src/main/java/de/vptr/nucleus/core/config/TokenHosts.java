package de.vptr.nucleus.core.config;

import java.net.URI;
import java.util.Map;

/**
 * Reads the {@code tokenHost} of an upstream, with the defaults for well-known registries that have their tokens made
 * at another host than their own. Each entry notes how and when it was checked.
 */
final class TokenHosts {

    private static final Map<String, String> KNOWN = Map.of(
            // Each is the host of the realm in the Bearer challenge that GET /v2/ without a login got from the
            // registry, by curl on 2026-12-27.
            "registry-1.docker.io", "auth.docker.io", "registry.gitlab.com", "gitlab.com");

    private TokenHosts() {
    }

    /** The host of the key, else the known one for the host of the URL, else the URL's own host and port. */
    static String of(final YamlNode upstream, final URI url) {
        return upstream.find("tokenHost").map(ConfigLoader::allowedHost)
                .orElseGet(() -> KNOWN.getOrDefault(url.getHost(), url.getRawAuthority()));
    }
}
