package de.vptr.nucleus.core.config;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/** Reads and checks who may read: the tokens of the configuration file, and each repository's {@code access}. */
final class AccessLoader {

    private static final int DATE_LENGTH = "YYYY-MM-DD".length();

    private AccessLoader() {
    }

    static List<AccessToken> tokens(final YamlNode node) {
        final var tokens = new LinkedHashMap<Digest, AccessToken>();
        node.mapping().forEach((name, child) -> {
            final var token = token(name, child);
            final var first = tokens.putIfAbsent(token.sha256(), token);
            if (first != null) {
                throw child.get("sha256").error("same hash as token \"" + first.name() + "\"");
            }
        });
        return List.copyOf(tokens.values());
    }

    // An expired token loads: refusing the start would take the anonymous repositories down too.
    private static AccessToken token(final String name, final YamlNode node) {
        if (Repository.ANONYMOUS.equals(name)) {
            throw node.error("no token may have this name, which in access means everyone");
        }
        node.only("sha256", "expires");
        return new AccessToken(name, sha256(node.get("sha256")), date(node.get("expires")));
    }

    static Digest sha256(final YamlNode node) {
        try {
            return new Digest(DigestAlgorithm.SHA256, node.text());
        } catch (final IllegalArgumentException _) { // its message may quote the value
            throw node.error("must be a SHA-256 as 64 hex digits");
        }
    }

    private static LocalDate date(final YamlNode node) {
        final var problem = "must be a date as YYYY-MM-DD";
        try {
            // The parser alone also takes a signed year with more digits.
            if (node.text().length() != DATE_LENGTH) {
                throw node.error(problem);
            }
            return LocalDate.parse(node.text());
        } catch (final DateTimeParseException _) { // its message quotes the value
            throw node.error(problem);
        }
    }

    /** The names in {@code access}, each a token's or {@code anonymous}, which stands alone. */
    static Set<String> access(final YamlNode node, final Set<String> tokenNames) {
        final var known = new HashSet<>(tokenNames);
        known.add(Repository.ANONYMOUS);
        final var access = new HashSet<String>();
        for (final var item : node.list()) {
            final var name = item.text();
            if (!known.contains(name)) {
                throw item.error("must be anonymous or the name of a token");
            }
            if (!access.add(name)) {
                throw item.error("listed twice");
            }
        }
        if (access.size() > 1 && access.contains(Repository.ANONYMOUS)) {
            throw node.error("must name anonymous alone or only tokens");
        }
        return access;
    }

    /**
     * Refuses at {@code access} to open a repository to all if an upstream has credentials that do not declare
     * {@code readsOnlyPublic}.
     */
    static void checkLogins(final YamlNode access, final Repository repository) {
        if (repository.isAnonymous() && repository.upstreams().stream()
                .flatMap(upstream -> upstream.credentials().stream()).anyMatch(login -> !login.readsOnlyPublic())) {
            throw access.error("must not be anonymous, since an upstream has credentials without readsOnlyPublic:"
                    + " anyone could read what that login can");
        }
    }
}
