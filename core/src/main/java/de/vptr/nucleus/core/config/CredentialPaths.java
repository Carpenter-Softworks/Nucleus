package de.vptr.nucleus.core.config;

import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Reads the {@code credentialPaths} of an upstream. */
final class CredentialPaths {

    /**
     * No leading slash, an empty or a dot segment, or a character other than letters, digits and
     * {@code !$&'()+,-.:=@_~}. A link's path is compared as written, and of all others it can hold only {@code %},
     * {@code *} and {@code ;} as they are, which are left out: an escape could be written in several ways, and a
     * {@code *} would stand for itself alone. An entry that matches nothing gives no sign.
     */
    private static final Pattern BAD = Pattern.compile("^(?!/)|[^/A-Za-z0-9!$&'()+,.:=@_~-]|//|/\\.\\.?(/|$)");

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
            throw node.error("must be a path on the upstream's host, such as /api/v4/projects/, with a leading slash, "
                    + "without an empty or a dot segment, and of ASCII letters, digits and !$&'()+,-.:=@_~ only");
        }
        return path.endsWith("/") ? path : path + "/";
    }
}
