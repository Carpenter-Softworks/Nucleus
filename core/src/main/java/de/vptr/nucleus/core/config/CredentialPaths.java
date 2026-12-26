package de.vptr.nucleus.core.config;

import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Reads the {@code credentialPaths} of an upstream. */
final class CredentialPaths {

    /**
     * No leading slash, a character outside printable ASCII or a space, one of {@code %*;?#\}, an empty segment or a
     * dot segment. A {@code *} would stand for itself alone, and a rule that matches nothing gives no sign.
     */
    private static final Pattern BAD = Pattern.compile("^(?!/)|[^!-~]|[%*;?#\\\\]|//|/\\.\\.?(/|$)");

    private CredentialPaths() {
    }

    /** The paths, each with a trailing slash, none without the key. It needs {@code credentials}. */
    static Set<String> of(final YamlNode upstream) {
        return upstream.find("credentialPaths").map(paths -> {
            if (upstream.find("credentials").isEmpty()) {
                throw paths.error("is of use only with credentials");
            }
            return paths.list().stream().map(CredentialPaths::path).collect(Collectors.toSet());
        }).orElse(Set.of());
    }

    private static String path(final YamlNode node) {
        final var path = node.text();
        if (BAD.matcher(path).find()) {
            throw node.error("must be a path on the upstream's host, such as /api/v4/projects/, in printable ASCII, "
                    + "with a leading slash and without an empty or a dot segment, a space or any of %*;?#\\");
        }
        return path.endsWith("/") ? path : path + "/";
    }
}
