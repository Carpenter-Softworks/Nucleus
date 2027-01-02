package de.vptr.nucleus.core.config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Reads and checks the configuration file. */
public final class ConfigLoader {

    private static final String BAD_URL =
            "must be an https URL with a valid host, without a final dot, and a valid port";
    private static final String BAD_HOST =
            "must be a valid host or host:port, without a scheme, path, login, wildcard or final dot";
    /** An IPv6 address, or labels as short as DNS takes them. No host in a certificate ends in a dot. */
    private static final Pattern HOST = Pattern.compile("(?i)\\[.*]|[a-z0-9-]{1,63}(\\.[a-z0-9-]{1,63})*");
    private static final int HTTPS_PORT = 443;
    private static final int MAX_PORT = 65_535;

    private static final Duration DEFAULT_TTL = Duration.ofMinutes(10);
    private static final Duration DEFAULT_MAX_STALE = Duration.ofDays(7);

    /** A character outside printable ASCII, an escape, a semicolon, an empty segment or a dot segment. */
    private static final Pattern NOT_PLAIN = Pattern.compile("[^ -~]|[%;]|//|/\\.\\.?(/|$)");

    private ConfigLoader() {
    }

    /**
     * Loads the file, with the secrets it refers to.
     *
     * @param warnings
     *            takes one line for each entry that is accepted but is probably a mistake, with the file, the line, the
     *            key path and the problem, and never a value; also if a later problem stops the load
     * @throws ConfigException
     *             at the first problem found; a file nested thousands of levels deep ends in a
     *             {@link StackOverflowError} instead, which stops the start all the same
     */
    public static NucleusConfig load(final Path file, final Map<String, String> environment,
            final Consumer<String> warnings) {
        final var repositories = new ArrayList<Repository>();
        final var owners = new HashMap<URI, String>();
        final var root = YamlNode.read(file, warnings).only("repositories", "store", "downloads", "limits", "tokens",
                "deniedDigests", "ui");
        final var tokens = root.find("tokens").map(AccessLoader::tokens).orElse(List.of());
        final var tokenNames = tokens.stream().map(AccessToken::name).collect(Collectors.toSet());
        final var nodes = root.get("repositories").mapping();
        nodes.forEach((name, node) -> {
            final var repository = repository(name, node, tokenNames, environment);
            final var owner = owners.putIfAbsent(repository.publicUrl(), name);
            if (owner != null) {
                throw node.get("publicUrl").error("same URL as repository \"" + owner + "\"");
            }
            repositories.add(repository);
        });
        RegistryPaths.check(repositories, nodes);
        return new NucleusConfig(repositories, tokens, store(root.get("store")),
                root.find("downloads").map(ConfigLoader::downloads).orElse(Downloads.DEFAULTS),
                root.find("limits").map(ConfigLoader::limits).orElse(Limits.DEFAULTS),
                DeniedContent.digests(root.find("deniedDigests")), root.find("ui").map(node -> ui(node, repositories)));
    }

    // A trusted proxy's X-Forwarded-Port changes the port in Host, so the UI's host name must be no repository's.
    private static Ui ui(final YamlNode node, final List<Repository> repositories) {
        node.only("host", "proofSha256");
        final var host = node.get("host");
        final var ui = new Ui(URI.create("https://" + allowedHost(host)), AccessLoader.sha256(node.get("proofSha256")));
        repositories.stream().filter(repository -> repository.publicUrl().getHost().equals(ui.url().getHost()))
                .findFirst().ifPresent(repository -> {
                    throw host.error("is the host of the publicUrl of repository \"" + repository.name()
                            + "\"; the UI needs one of its own");
                });
        return ui;
    }

    private static Store store(final YamlNode node) {
        node.only("directory", "quota");
        return new Store(absolutePath(node.get("directory")), Quantities.size(node.get("quota")));
    }

    private static Downloads downloads(final YamlNode node) {
        node.only("total", "perUpstream", "perClient", "perClientWhenIdle");
        final var defaults = Downloads.DEFAULTS;
        return new Downloads(count(node, "total", defaults.total()), count(node, "perUpstream", defaults.perUpstream()),
                count(node, "perClient", defaults.perClient()),
                count(node, "perClientWhenIdle", defaults.perClientWhenIdle()));
    }

    private static Limits limits(final YamlNode node) {
        node.only("lookUps", "pypiPages");
        return new Limits(count(node, "lookUps", Limits.DEFAULTS.lookUps()),
                node.find("pypiPages").map(Quantities::size).orElse(Limits.DEFAULTS.pypiPages()));
    }

    private static int count(final YamlNode node, final String key, final int fallback) {
        return node.find(key).map(Quantities::count).orElse(fallback);
    }

    private static Freshness freshness(final YamlNode repository) {
        return new Freshness(repository.find("ttl").map(Quantities::duration).orElse(DEFAULT_TTL),
                repository.find("maxStale").map(Quantities::duration).orElse(DEFAULT_MAX_STALE),
                repository.find("whenRemoved").map(ConfigLoader::keepRemoved).orElse(false));
    }

    private static boolean keepRemoved(final YamlNode node) {
        return switch (node.text()) {
            case "stop" -> false;
            case "keep" -> true;
            default -> throw node.error("must be stop or keep");
        };
    }

    private static Path absolutePath(final YamlNode node) {
        final var problem = "must be an absolute path";
        try {
            final var path = Path.of(node.text());
            if (!path.isAbsolute()) {
                throw node.error(problem);
            }
            return path;
        } catch (final InvalidPathException _) { // its message quotes the path
            throw node.error(problem);
        }
    }

    private static Repository repository(final String name, final YamlNode node, final Set<String> tokenNames,
            final Map<String, String> environment) {
        node.only("format", "publicUrl", "access", "upstreams", "quota", "ttl", "maxStale", "whenRemoved",
                "deniedPaths", "artifactBaseUrl");
        final var format = format(node.get("format"));
        final var publicUrl = url(node.get("publicUrl"));
        final var upstreams = upstreams(node.get("upstreams"), environment);
        final var access = node.get("access");
        final var artifactBaseUrl = node.find("artifactBaseUrl").map(found -> {
            if (format != Format.PYPI) {
                throw found.error("is of use only with the format pypi");
            }
            return url(found);
        });
        final var repository = new Repository(name, format, publicUrl, AccessLoader.access(access, tokenNames),
                upstreams, node.find("quota").map(Quantities::size), freshness(node),
                DeniedContent.paths(node.find("deniedPaths"), format), artifactBaseUrl);
        AccessLoader.checkLogins(access, repository);
        return repository;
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
            final var upstream = upstream(item, environment);
            if (upstreams.putIfAbsent(upstream.url(), upstream) != null) {
                throw item.get("url").error("listed twice");
            }
        }
        return List.copyOf(upstreams.values());
    }

    private static Upstream upstream(final YamlNode node, final Map<String, String> environment) {
        node.only("url", "credentials", "credentialPaths", "allowedHosts", "privateAddresses", "caFile", "tokenHost");
        final var url = url(node.get("url"));
        return new Upstream(url, node.find("credentials").map(found -> credentials(found, environment)),
                CredentialPaths.of(node),
                node.find("allowedHosts")
                        .map(hosts -> hosts.list().stream().map(ConfigLoader::allowedHost).collect(Collectors.toSet()))
                        .orElseGet(() -> DownloadHosts.of(url.getHost())),
                node.find("privateAddresses")
                        .map(ranges -> ranges.list().stream().map(ConfigLoader::privateRange).toList())
                        .orElse(List.of()),
                node.find("caFile").map(ConfigLoader::authorities).orElse(List.of()), TokenHosts.of(node, url));
    }

    /** A {@code host} or {@code host:port} in lower case, without {@code :443}. */
    static String allowedHost(final YamlNode node) {
        final var text = node.text();
        try {
            final var url = new URI("https://" + text);
            final var port = url.getPort() == -1 ? "" : ":" + url.getPort();
            // Equal only if the text holds nothing but a host and a port.
            if (!hasHttpsAddress(url) || !text.equals(url.getHost() + port) || NOT_PLAIN.matcher(text).find()) {
                throw node.error(BAD_HOST);
            }
            return (url.getPort() == HTTPS_PORT ? url.getHost() : text).toLowerCase(Locale.ROOT);
        } catch (final URISyntaxException _) { // its message quotes the value
            throw node.error(BAD_HOST);
        }
    }

    private static AddressRange privateRange(final YamlNode node) {
        try {
            final var range = AddressRange.parse(node.text());
            if (!NonPublicAddresses.include(range)) {
                throw node.error("must lie inside a range of addresses that are not public");
            }
            return range;
        } catch (final IllegalArgumentException _) { // its message may quote the value
            throw node.error("must be a range such as 192.168.1.0/24, with no bit set after the prefix");
        }
    }

    private static List<X509Certificate> authorities(final YamlNode node) {
        try {
            final var content = new ByteArrayInputStream(Files.readAllBytes(absolutePath(node)));
            final var certificates = CertificateFactory.getInstance("X.509").generateCertificates(content).stream()
                    .map(X509Certificate.class::cast).toList();
            // The factory does not complain about a file without any, and none would mean the public CAs.
            if (certificates.isEmpty()) {
                throw node.error("names a file without a PEM certificate");
            }
            return certificates;
        } catch (final IOException | CertificateException e) {
            throw unreadable(node, e);
        }
    }

    /** Names only the cause's class: it may quote the path or the file, either of which may be a misplaced secret. */
    private static ConfigException unreadable(final YamlNode node, final Exception cause) {
        return node.error("names a file that cannot be read (" + cause.getClass().getSimpleName() + ")");
    }

    private static Credentials credentials(final YamlNode node, final Map<String, String> environment) {
        node.only("username", "password", "readsOnlyPublic");
        return new Credentials(username(node.get("username")), password(node.get("password"), environment),
                node.find("readsOnlyPublic").map(YamlNode::trueOrFalse).orElse(false));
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
        if (!Set.of(Set.of("env"), Set.of("file")).contains(keys)) {
            throw node.error("must have exactly one of: env, file");
        }
        return keys.contains("env") ? fromEnvironment(node.get("env"), environment) : fromFile(node.get("file"));
    }

    private static Secret fromEnvironment(final YamlNode node, final Map<String, String> environment) {
        return secret(node, Optional.ofNullable(environment.get(node.text()))
                .orElseThrow(() -> node.error("names an environment variable that is not set")));
    }

    private static Secret fromFile(final YamlNode node) {
        try {
            return secret(node, Files.readString(absolutePath(node)).replaceFirst("\\r?\\n\\z", ""));
        } catch (final IOException e) {
            throw unreadable(node, e);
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
        return String.valueOf(url.getScheme()).matches("(?i)https") && url.getHost() != null
                && HOST.matcher(url.getHost()).matches() && url.getPort() != 0 && url.getPort() <= MAX_PORT;
    }
}
