package de.vptr.nucleus.core.config;

import java.util.Map;
import java.util.Set;

/**
 * The hosts that well-known registries send downloads to, for an upstream without {@code allowedHosts}. Each entry
 * notes how and when it was checked. {@code registry.k8s.io} is left out on purpose: its project says that its hosts
 * change at any time and advises against allow-listing them (on 2026-12-25 manifests came from a host that depends on
 * the region).
 */
final class DownloadHosts {

    private static final Map<String, Set<String>> KNOWN = Map.of(
            // Every file URL of a project page, 2026-12-25.
            "pypi.org", Set.of("files.pythonhosted.org"),
            // A pull on 2026-12-25, and Docker's allow-list page.
            "registry-1.docker.io", Set.of("production.cloudfront.docker.com"),
            // A pull on 2026-12-25.
            "ghcr.io", Set.of("pkg-containers.githubusercontent.com"),
            // A pull on 2026-12-27.
            "public.ecr.aws", Set.of("d2glxqk2uabbnd.cloudfront.net"),
            // A pull on 2026-12-27.
            "registry.gitlab.com", Set.of("cdn.registry.gitlab-static.net"),
            // Files of a plugin and of its dependency, 2026-12-25.
            "plugins.gradle.org", Set.of("plugins-artifacts.gradle.org", "repo.maven.apache.org"),
            // A pull on 2026-12-25 (cdn01), and the OpenShift firewall guide.
            "quay.io", Set.of("cdn.quay.io", "cdn01.quay.io", "cdn02.quay.io", "cdn03.quay.io", "cdn04.quay.io",
                    "cdn05.quay.io", "cdn06.quay.io"));

    private DownloadHosts() {
    }

    /** The known download hosts of the registry at this lower-case host, or none. */
    static Set<String> of(final String host) {
        return KNOWN.getOrDefault(host, Set.of());
    }
}
