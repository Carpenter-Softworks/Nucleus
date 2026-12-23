package de.vptr.nucleus.core.config;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Reads and checks the configuration file. */
public final class ConfigLoader {

    private static final String BAD_URL = "must be an https URL with a host and a valid port";
    private static final int HTTPS_PORT = 443;
    private static final int MAX_PORT = 65_535;

    /** A character outside printable ASCII, an escape, an empty segment or a dot segment. */
    private static final Pattern NOT_PLAIN = Pattern.compile("[^ -~]|%|//|/\\.\\.?(/|$)");

    private ConfigLoader() {
    }

    /**
     * Loads the file, with the secrets it refers to.
     *
     * @throws ConfigException
     *             at the first problem found; a file nested thousands of levels deep ends in a
     *             {@link StackOverflowError} instead, which stops the start all the same
     */
    public static NucleusConfig load(final Path file, final Map<String, String> environment) {
        final var repositories = new ArrayList<Repository>();
        final var owners = new HashMap<URI, String>();
        YamlNode.read(file).only("repositories").get("repositories").mapping().forEach((name, node) -> {
            final var repository = repository(name, node, environment);
            final var owner = owners.putIfAbsent(repository.publicUrl(), name);
            if (owner != null) {
                throw node.get("publicUrl").error("same URL as repository \"" + owner + "\"");
            }
            repositories.add(repository);
        });
        return new NucleusConfig(repositories);
    }

    private static Repository repository(final String name, final YamlNode node,
            final Map<String, String> environment) {
        node.only("format", "publicUrl", "upstreams");
        return new Repository(name, format(node.get("format")), url(node.get("publicUrl")),
                upstreams(node.get("upstreams"), environment));
    }

    private static Format format(final YamlNode node) {
        final var name = node.text();
        return Arrays.stream(Format.values()).filter(format -> format.toString().equals(name)).findFirst()
                .orElseThrow(() -> node.error("unknown format; expected one of: "
                        + String.join(", ", Arrays.stream(Format.values()).map(Format::toString).toList())));
    }

    private static List<Upstream> upstreams(final YamlNode node, final Map<String, String> environment) {
        final var upstreams = new LinkedHashMap<URI, Upstream>();
        for (final var item : node.list()) {
            final var url = url(item.only("url", "credentials").get("url"));
            final var credentials = item.find("credentials").map(found -> credentials(found, environment));
            if (upstreams.putIfAbsent(url, new Upstream(url, credentials)) != null) {
                throw item.get("url").error("listed twice");
            }
        }
        return List.copyOf(upstreams.values());
    }

    private static Credentials credentials(final YamlNode node, final Map<String, String> environment) {
        node.only("username", "password");
        return new Credentials(username(node.get("username")), password(node.get("password"), environment));
    }

    private static String username(final YamlNode node) {
        final var name = node.text();
        if (name.contains(":") || hasControlCharacter(name)) {
            throw node.error("must not hold a colon or a control character");
        }
        return name;
    }

    private static Secret password(final YamlNode node, final Map<String, String> environment) {
        final var keys = node.mapping("must be {file: …} or {env: …}; a secret is never written in this file").keySet();
        if (!Set.of("env").equals(keys) && !Set.of("file").equals(keys)) {
            throw node.error("must have exactly one of: env, file");
        }
        return keys.contains("env") ? fromEnvironment(node.get("env"), environment) : fromFile(node.get("file"));
    }

    private static Secret fromEnvironment(final YamlNode node, final Map<String, String> environment) {
        return secret(node, Optional.ofNullable(environment.get(node.text()))
                .orElseThrow(() -> node.error("names an environment variable that is not set")));
    }

    // The cause quotes the path, which may be a secret written in the wrong place.
    @SuppressWarnings("PMD.PreserveStackTrace")
    private static Secret fromFile(final YamlNode node) {
        try {
            final var file = Path.of(node.text());
            if (!file.isAbsolute()) {
                throw node.error("must be an absolute path");
            }
            return secret(node, Files.readString(file).replaceFirst("\\r?\\n\\z", ""));
        } catch (final IOException | InvalidPathException e) {
            throw node.error("names a file that cannot be read (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static Secret secret(final YamlNode source, final String value) {
        if (value.isEmpty()) {
            throw source.error("the secret is empty");
        }
        if (hasControlCharacter(value) || value.contains("\uFEFF")) {
            throw source.error("the secret holds a control character or a byte order mark");
        }
        return new Secret(value);
    }

    private static boolean hasControlCharacter(final String value) {
        return value.chars().anyMatch(Character::isISOControl);
    }

    /** The URL with a lower-case host, without the default port, and with a path that ends in a slash. */
    private static URI url(final YamlNode node) {
        try {
            final var url = new URI(node.text());
            check(url, node);
            final var path = url.getRawPath();
            return new URI("https", null, url.getHost().toLowerCase(Locale.ROOT),
                    url.getPort() == HTTPS_PORT ? -1 : url.getPort(), path.endsWith("/") ? path : path + "/", null,
                    null);
        } catch (final URISyntaxException _) { // its message quotes the URL
            throw node.error(BAD_URL);
        }
    }

    private static void check(final URI url, final YamlNode node) {
        if (!hasHttpsAddress(url)) {
            throw node.error(BAD_URL);
        }
        if (url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null) {
            throw node.error("must not carry user info, a query or a fragment");
        }
        if (NOT_PLAIN.matcher(url.getHost() + url.getRawPath()).find()) {
            throw node.error("must have a plain host and a plain, normalized path");
        }
    }

    private static boolean hasHttpsAddress(final URI url) {
        return String.valueOf(url.getScheme()).matches("(?i)https") && url.getHost() != null && url.getPort() != 0
                && url.getPort() <= MAX_PORT;
    }
}
