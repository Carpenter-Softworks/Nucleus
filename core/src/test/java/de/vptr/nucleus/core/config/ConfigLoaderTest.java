package de.vptr.nucleus.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

@SuppressWarnings("PMD.TooManyMethods") // one or more tests for each key of the file, and their helpers
class ConfigLoaderTest {

    private static final String STORE = """
            store:
              directory: /var/lib/nucleus
              quota: 200 GiB
            """;
    private static final String REPOSITORIES = """
            repositories:
              npm:
                format: npm
                publicUrl: https://npm.example.org/
                upstreams:
                  - url: https://registry.npmjs.org/
                    credentials:
                      username: bob
                      password: {env: TOKEN}
            """;
    /** The last key of {@code npm}, on line 10. */
    private static final String ACCESS = "    access: [ci]\n";
    /** Made up: no token has this hash. */
    private static final String HASH = "ab".repeat(32);
    private static final String LAST_DAY = "2027-12-31";
    private static final String TOKENS = """
            tokens:
              ci:
                sha256: %s
                expires: %s
            """.formatted(HASH, LAST_DAY);
    private static final String VALID = REPOSITORIES + ACCESS + STORE + TOKENS;
    private static final String UI_HOST = "nucleus.example.org";
    /** The section {@code ui}, on lines 18 to 20 after {@link #VALID}. */
    private static final String UI = """
            ui:
              host: %s
              proofSha256: %s
            """.formatted(UI_HOST, HASH);
    private static final String FORMAT = "format: npm";
    private static final String PUBLIC_URL = "https://npm.example.org/";
    private static final String UPSTREAM_URL = "https://registry.npmjs.org/";
    private static final String PASSWORD = "{env: TOKEN}";
    /** The password with the key that follows it, on line 10. */
    private static final String DECLARED = PASSWORD + "\n          readsOnlyPublic: true";

    private static final String BAD_FORMAT = ":3: repositories.npm.format: ";
    private static final String BAD_PUBLIC_URL = ":4: repositories.npm.publicUrl: ";
    private static final String BAD_PASSWORD = ":9: repositories.npm.upstreams[0].credentials.password";
    private static final String BAD_USERNAME = ":8: repositories.npm.upstreams[0].credentials.username: ";
    private static final String UNDER_REGISTRY = "must not begin with /v2/, where the OCI registry of this host is";
    private static final String NOT_PLAIN_KEY =
            "has a key that is not a plain name: letters, digits and hyphens, starting with a letter or digit";
    private static final String BAD_TAG = "must not be null, carry a tag or use ${…}";
    private static final String BAD_NAME = "must not hold a colon or a control character";
    private static final String BAD_SYNTAX = ": cannot be parsed as YAML";
    private static final String UNSAFE_SECRET = "the secret holds a control character or a byte order mark";
    private static final String BAD_URL =
            "must be an https URL with a valid host, without a final dot, and a valid port";
    private static final String BAD_HOST = ":7: repositories.npm.upstreams[0].allowedHosts[0]: "
            + "must be a valid host or host:port, without a scheme, path, login, wildcard or final dot";
    private static final String BAD_TOKEN_HOST = BAD_HOST.replace("allowedHosts[0]", "tokenHost");
    private static final String PATHS_KEY = ":7: repositories.npm.upstreams[0].credentialPaths: ";
    private static final String BAD_CREDENTIAL_PATH = ":7: repositories.npm.upstreams[0].credentialPaths[0]: "
            + "must be a path on the upstream's host, such as /api/v4/projects/, with a leading slash, without an "
            + "empty or a dot segment, and of ASCII letters, digits and !$&'()+,-.:=@_~ only";
    /** One character more than a label of a host may have. */
    private static final String LONG_LABEL = "a".repeat(64);
    private static final String BAD_RANGE = ":7: repositories.npm.upstreams[0].privateAddresses[0]: ";
    private static final String NOT_A_RANGE =
            "must be a range such as 192.168.1.0/24, with no bit set after the prefix";
    private static final String PUBLIC_RANGE = "must lie inside a range of addresses that are not public";
    private static final String BAD_CA = ":7: repositories.npm.upstreams[0].caFile: ";
    private static final String NO_PEM = "names a file without a PEM certificate";
    /** Stands for the test's temporary directory in a row of {@link #reportsFirstProblem}. */
    private static final String HERE = "$DIR";
    private static final String BAD_PATH = "must be an absolute path";
    private static final String BAD_SIZE = "must be a whole number of MiB, GiB or TiB above zero, such as 20 GiB";
    private static final String DIRECTORY = "/var/lib/nucleus";
    private static final String QUOTA = "200 GiB";
    private static final String BAD_DIRECTORY = ":12: store.directory: ";
    private static final String BAD_QUOTA = ":13: store.quota: ";
    private static final String BAD_ACCESS = ":10: repositories.npm.access";
    private static final String LOGIN_OPENED =
            ": must not be anonymous, since an upstream has credentials without readsOnlyPublic: anyone could read what"
                    + " that login can";
    private static final String BAD_SHA256 = ":16: tokens.ci.sha256: must be a SHA-256 as 64 hex digits";
    private static final String BAD_DATE = ":17: tokens.ci.expires: must be a date as YYYY-MM-DD";
    private static final String BAD_DURATION =
            "must be a whole number of up to four digits of seconds, minutes, hours or days, such as 10 minutes";
    private static final String BAD_REMOVAL = "must be stop or keep";
    private static final String BAD_COUNT = "must be a whole number from 1 to 9999";
    private static final String BAD_UI_HOST =
            ":19: ui.host: must be a valid host or host:port, without a scheme, path, login, wildcard or final dot";
    private static final String BAD_PROOF = ":20: ui.proofSha256: must be a SHA-256 as 64 hex digits";
    private static final String TAKEN_UI_HOST =
            ":19: ui.host: is the host of the publicUrl of repository \"npm\"; the UI needs one of its own";
    /** The start of the file with one more repository, on six lines, before {@code npm}. */
    private static final String FIRST_REPOSITORY = """
            repositories:
              first:
                format: npm
                publicUrl: https://first.example.org/
                access: [anonymous]
                upstreams:
                  - url: https://first.example.net/
            """;
    private static final String HEX = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static final Path EXAMPLE = Path.of("../docs/nucleus.example.yaml");
    private static final Map<String, String> ENVIRONMENT =
            Map.of("TOKEN", "hunter2", "EMPTY", "", "BROKEN", "a\nb", "MARKED", "\uFEFFhunter2");

    @TempDir
    private Path directory;
    private Path file;

    @BeforeEach
    void nameFiles() throws IOException {
        this.file = this.directory.resolve("nucleus.yaml");
        Files.writeString(this.directory.resolve("notes.txt"), "not a certificate\n");
    }

    @ParameterizedTest
    @MethodSource
    void reportsFirstProblem(final String yaml, final String problem) throws IOException {
        final var exception = this.loadInvalid(yaml.replace(HERE, this.directory.toString()));
        assertEquals(this.file + problem, exception.getMessage());
        assertNull(exception.getCause());
    }

    @SuppressWarnings("PMD.AvoidUsingHardCodedIP") // a range is part of what is refused
    static Stream<Arguments> reportsFirstProblem() {
        return Stream.of(
                // The document
                arguments("", ": is empty"), arguments("# only a comment\n", ": is empty"),
                arguments("repositories: {}\n---\nrepositories: {}\n", ":2" + BAD_SYNTAX),
                arguments("repositories:\n  npm: [\n", ":3" + BAD_SYNTAX),
                arguments("repositories:\r\n  npm: \u0007\r\n", ":2" + BAD_SYNTAX),
                arguments("%YAML 3.0\n---\nrepositories: {}\n", BAD_SYNTAX),
                arguments("repositories: \"\\UFFFFFFFF\"\n", BAD_SYNTAX),

                // Kinds and emptiness
                arguments("- repositories\n", ":1: configuration: must be a mapping"),
                arguments("repositories: npm\n", ":1: repositories: must be a mapping"),
                arguments("repositories:\n  npm: [format]\n", ":2: repositories.npm: must be a mapping"),
                arguments(with("npm.example.org/", "npm.example.org/\n    upstreams: npm\n  other:"),
                        ":5: repositories.npm.upstreams: must be a list"),
                arguments(with(FORMAT, "format: [npm]"), BAD_FORMAT + "must be a single value"),
                arguments("---\n", ":2: configuration: must not be empty"),
                arguments("repositories:\n", ":1: repositories: must not be empty"),
                arguments("repositories: {}\n", ":1: repositories: must not be empty"),
                arguments(with(FORMAT, "format: ''"), BAD_FORMAT + "must not be empty"),
                arguments("repositories: {npm: {format: npm, publicUrl: 'https://npm.example.org', upstreams: []}}\n",
                        ":1: repositories.npm.upstreams: must not be empty"),

                // Keys
                arguments(with("npm:", "npm.js:"), ":2: repositories: " + NOT_PLAIN_KEY),
                arguments(with("npm:", "-npm:"), ":2: repositories: " + NOT_PLAIN_KEY),
                arguments(with(FORMAT, "? [format]\n    : npm"), ":3: repositories.npm: " + NOT_PLAIN_KEY),
                arguments(with(FORMAT, "<<: {format: npm}"), ":3: repositories.npm: " + NOT_PLAIN_KEY),
                arguments(with(FORMAT, "format: npm\n    format: npm"), ":4: repositories.npm: duplicate key"),
                arguments("repository: {}\n",
                        ":1: configuration: unknown key; expected one of: repositories, store, downloads, limits, "
                                + "tokens, deniedDigests, ui"),
                arguments(with(FORMAT, "format: npm\n    timeToLive: 5"),
                        ":4: repositories.npm: unknown key; expected one of: format, publicUrl, access, upstreams, "
                                + "quota, ttl, maxStale, whenRemoved, deniedPaths, artifactBaseUrl"),
                arguments(with(FORMAT, ""), ":2: repositories.npm: missing key \"format\""),
                arguments(with("username: bob", ""),
                        ":7: repositories.npm.upstreams[0].credentials: missing key \"username\""),

                // Where a PyPI index has its files: the rules of any URL
                arguments(with(FORMAT, "format: pypi\n    artifactBaseUrl: http://files.example.org/"),
                        ":4: repositories.npm.artifactBaseUrl: " + BAD_URL),
                arguments(with(FORMAT, "format: pypi\n    artifactBaseUrl: https://files.example.org/?a=b"),
                        ":4: repositories.npm.artifactBaseUrl: must not carry user info, a query or a fragment"),

                // Anchors and aliases
                arguments(with(FORMAT, "format: &a npm"), BAD_FORMAT + "must not use an anchor or an alias"),
                arguments(with(FORMAT, "&a format: npm"), ":3: repositories.npm: " + NOT_PLAIN_KEY),

                // Tags and nulls
                arguments(with("username: bob", "username: ~"), BAD_USERNAME + BAD_TAG),
                arguments(with("username: bob", "username: null"), BAD_USERNAME + BAD_TAG),
                arguments(with("username: bob", "username: Null"), BAD_USERNAME + BAD_TAG),
                arguments(with("username: bob", "username: NULL"), BAD_USERNAME + BAD_TAG),
                arguments(with("username: bob", "username: !env NAME"), BAD_USERNAME + BAD_TAG),
                arguments(with("username: bob", "username: ${NAME}"), BAD_USERNAME + BAD_TAG),

                // Usernames
                arguments(with("username: bob", "username: 'bob:x'"), BAD_USERNAME + BAD_NAME),
                arguments(with("username: bob", "username: \"bob\\tx\""), BAD_USERNAME + BAD_NAME),

                // Values
                arguments(with(FORMAT, "format: NPM"),
                        BAD_FORMAT + "unknown format; expected one of: apt, maven, npm, nvd, oci, p2, pypi"),
                arguments(REPOSITORIES + ACCESS + """
                          copy:
                            format: npm
                            publicUrl: https://NPM.example.org:443
                            upstreams: [{url: https://registry.npmjs.org/}]
                            access: [ci]
                        """ + TOKENS, ":13: repositories.copy.publicUrl: same URL as repository \"npm\""),

                // Paths of the OCI registry
                arguments(
                        withRepositories(repository("first", "oci", "https://o.example.org/"),
                                repository("second", "oci", "https://O.example.org:443/v2")),
                        ":18: repositories.second.publicUrl: " + UNDER_REGISTRY),
                arguments(
                        withRepositories(repository("first", "oci", "https://o.example.org/v2/x/"),
                                repository("second", "oci", "https://o.example.org/")),
                        ":13: repositories.first.publicUrl: " + UNDER_REGISTRY),
                arguments(
                        withRepositories(repository("first", "oci", "https://o.example.org/ghcr.io/"),
                                repository("second", "maven", "https://o.example.org/v2/maven/")),
                        ":18: repositories.second.publicUrl: " + UNDER_REGISTRY),
                arguments(
                        withRepositories(repository("first", "maven", "https://o.example.org/v2/"),
                                repository("second", "oci", "https://o.example.org/ghcr.io/")),
                        ":13: repositories.first.publicUrl: " + UNDER_REGISTRY),
                arguments(with(PUBLIC_URL, "https://npm.example.org/v2/").replace(FORMAT, "format: oci"),
                        BAD_PUBLIC_URL + UNDER_REGISTRY),

                arguments(REPOSITORIES + "      - url: https://registry.npmjs.org\n",
                        ":10: repositories.npm.upstreams[1].url: listed twice"),
                arguments(with(UPSTREAM_URL, "http://registry.npmjs.org/"),
                        ":6: repositories.npm.upstreams[0].url: " + BAD_URL),

                // Hosts
                arguments(with(PUBLIC_URL, "https://npm.example.org./"), BAD_PUBLIC_URL + BAD_URL),
                arguments(with(PUBLIC_URL, "https://" + LONG_LABEL + ".example.org/"), BAD_PUBLIC_URL + BAD_URL),
                arguments(with(UPSTREAM_URL, "https://pypi.org./"),
                        ":6: repositories.npm.upstreams[0].url: " + BAD_URL),
                arguments(with(UPSTREAM_URL, "https://npm." + LONG_LABEL + "/"),
                        ":6: repositories.npm.upstreams[0].url: " + BAD_URL),
                arguments(withHost("files.example.org."), BAD_HOST),
                arguments(withHost("files.example.org.:8443"), BAD_HOST),
                arguments(withHost(LONG_LABEL + ".example.org"), BAD_HOST),

                // Download hosts
                arguments(withKey("allowedHosts: files.example.org"),
                        ":7: repositories.npm.upstreams[0].allowedHosts: must be a list"),
                arguments(withKey("allowedHosts: []"),
                        ":7: repositories.npm.upstreams[0].allowedHosts: must not be empty"),
                arguments(withHost("https://files.example.org"), BAD_HOST),
                arguments(withHost("files.example.org/path"), BAD_HOST),
                arguments(withHost("files.example.org/"), BAD_HOST),
                arguments(withHost("bob@files.example.org"), BAD_HOST), arguments(withHost("*.example.org"), BAD_HOST),
                arguments(withHost("files.example.org:0"), BAD_HOST),
                arguments(withHost("files.example.org:65536"), BAD_HOST),
                arguments(withHost("files.example.org:"), BAD_HOST),
                arguments(withHost("files.example.org:0443"), BAD_HOST),
                arguments(withHost("files example.org"), BAD_HOST), arguments(withHost("files.example.org "), BAD_HOST),
                arguments(withHost("files.example.org?a=b"), BAD_HOST),
                arguments(withHost("files_1.example.org"), BAD_HOST), arguments(withHost("[fe80::1%25eth0]"), BAD_HOST),

                // The host of the token service
                arguments(withKey("tokenHost: https://auth.example.org"), BAD_TOKEN_HOST),
                arguments(withKey("tokenHost: auth.example.org/token"), BAD_TOKEN_HOST),
                arguments(withKey("tokenHost: bob@auth.example.org"), BAD_TOKEN_HOST),
                arguments(withKey("tokenHost: auth.example.org:0"), BAD_TOKEN_HOST),
                arguments(withKey("tokenHost: [auth.example.org]"),
                        ":7: repositories.npm.upstreams[0].tokenHost: must be a single value"),

                // Paths for the login
                arguments(withKey("credentialPaths: /files/"), PATHS_KEY + "must be a list"),
                arguments(withKey("credentialPaths: []"), PATHS_KEY + "must not be empty"),
                arguments(with("credentials:\n          username: bob\n          password: {env: TOKEN}",
                        "credentialPaths: [/files/]"), PATHS_KEY + "is of use only with credentials"),
                arguments(withCredentialPath(""),
                        ":7: repositories.npm.upstreams[0].credentialPaths[0]: must not be empty"),
                arguments(withCredentialPath("api/v4/"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a "), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/ü"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a%2F"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/api/v4/projects/*/packages/npm/"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/api/v4/projects/<id>/packages/npm/"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/api/v4/projects/{id}/"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/projects/[0-9]+/"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a|b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a^b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a`b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a\"b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a;b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a?b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a#b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a\\b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("//"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a//b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a//"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/./a"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a/./b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a/."), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/../a"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a/../b"), BAD_CREDENTIAL_PATH),
                arguments(withCredentialPath("/a/.."), BAD_CREDENTIAL_PATH),

                // Private address ranges
                arguments(withRange("192.168.1.0"), BAD_RANGE + NOT_A_RANGE),
                arguments(withRange("192.168.1.0/33"), BAD_RANGE + NOT_A_RANGE),
                arguments(withRange("192.168.1.5/24"), BAD_RANGE + NOT_A_RANGE),
                arguments(withRange("registry.example.org/24"), BAD_RANGE + NOT_A_RANGE),
                arguments(withRange("0.0.0.0/0"), BAD_RANGE + PUBLIC_RANGE),
                arguments(withRange("::/0"), BAD_RANGE + PUBLIC_RANGE),
                arguments(withRange("93.184.216.0/24"), BAD_RANGE + PUBLIC_RANGE),
                arguments(withRange("2600::/16"), BAD_RANGE + PUBLIC_RANGE),
                arguments(withRange("172.0.0.0/8"), BAD_RANGE + PUBLIC_RANGE),

                // CA files
                arguments(withKey("caFile: ca.pem"), BAD_CA + "must be an absolute path"),
                arguments(withKey("caFile: /nonexistent/ca.pem"),
                        BAD_CA + "names a file that cannot be read (NoSuchFileException)"),
                arguments(withKey("caFile: \"/ca\\0\""), BAD_CA + BAD_PATH),
                arguments(withKey("caFile: " + HERE + "/notes.txt"),
                        BAD_CA + "names a file that cannot be read (CertificateException)"),
                arguments(withKey("caFile: /dev/null"), BAD_CA + NO_PEM),

                // Secrets
                arguments(with(PASSWORD, "hunter2"),
                        BAD_PASSWORD + ": must be {file: …} or {env: …}; a secret is never written in this file"),
                arguments(with(PASSWORD, "${TOKEN}"),
                        BAD_PASSWORD + ": must be {file: …} or {env: …}; a secret is never written in this file"),
                arguments(with(PASSWORD, "{vault: x}"), BAD_PASSWORD + ": must have exactly one of: env, file"),
                arguments(with(PASSWORD, "{env: TOKEN, file: /x}"),
                        BAD_PASSWORD + ": must have exactly one of: env, file"),
                arguments(with(PASSWORD, "{env: MISSING}"),
                        BAD_PASSWORD + ".env: names an environment variable that is not set"),
                arguments(with(PASSWORD, "{env: EMPTY}"), BAD_PASSWORD + ".env: the secret is empty"),
                arguments(with(PASSWORD, "{env: BROKEN}"), BAD_PASSWORD + ".env: " + UNSAFE_SECRET),
                arguments(with(PASSWORD, "{env: MARKED}"), BAD_PASSWORD + ".env: " + UNSAFE_SECRET),
                arguments(with(PASSWORD, "{file: secrets/npm}"), BAD_PASSWORD + ".file: must be an absolute path"),
                arguments(with(PASSWORD, "{file: /nonexistent/npm}"),
                        BAD_PASSWORD + ".file: names a file that cannot be read (NoSuchFileException)"),
                arguments(with(PASSWORD, "{file: \"/npm\\0\"}"), BAD_PASSWORD + ".file: " + BAD_PATH),

                // The store
                arguments(REPOSITORIES + ACCESS + TOKENS, ":1: configuration: missing key \"store\""),
                arguments(with(STORE, "store: /var/lib/nucleus\n"), ":11: store: must be a mapping"),
                arguments(with("quota: 200 GiB", "size: 200 GiB"),
                        ":13: store: unknown key; expected one of: directory, quota"),
                arguments(with("directory: /var/lib/nucleus", ""), ":11: store: missing key \"directory\""),
                arguments(with("quota: 200 GiB", ""), ":11: store: missing key \"quota\""),
                arguments(with(DIRECTORY, "var/lib/nucleus"), BAD_DIRECTORY + BAD_PATH),
                arguments(with(DIRECTORY, "\"/var\\0\""), BAD_DIRECTORY + BAD_PATH),
                arguments(with(FORMAT, "format: npm\n    quota: 1 KiB"), ":4: repositories.npm.quota: " + BAD_SIZE),

                // Places for downloads
                arguments(VALID + "downloads: 32\n", ":18: downloads: must be a mapping"),
                arguments(VALID + "downloads: {}\n", ":18: downloads: must not be empty"),
                arguments(VALID + "downloads:\n  perHost: 1\n",
                        ":19: downloads: unknown key; expected one of: total, perUpstream, perClient, "
                                + "perClientWhenIdle"),
                arguments(VALID + "downloads:\n  total:\n", ":19: downloads.total: must not be empty"),
                arguments(VALID + "downloads:\n  total: [1]\n", ":19: downloads.total: must be a single value"),

                // The limits of the machine
                arguments(VALID + "limits: 2\n", ":18: limits: must be a mapping"),
                arguments(VALID + "limits: {}\n", ":18: limits: must not be empty"),
                arguments(VALID + "limits:\n  perHost: 1\n",
                        ":19: limits: unknown key; expected one of: lookUps, pypiPages"),
                arguments(VALID + "limits:\n  lookUps:\n", ":19: limits.lookUps: must not be empty"),
                arguments(VALID + "limits:\n  pypiPages:\n", ":19: limits.pypiPages: must not be empty"),

                // Tokens
                arguments(with(TOKENS, "tokens: {}\n"), ":14: tokens: must not be empty"),
                arguments(with("  ci:\n", "  anonymous:\n"),
                        ":15: tokens.anonymous: no token may have this name, which in access means everyone"),
                arguments(with("sha256:", "token:"), ":16: tokens.ci: unknown key; expected one of: sha256, expires"),
                arguments(with("    sha256: " + HASH + "\n", ""), ":15: tokens.ci: missing key \"sha256\""),
                arguments(with("    expires: " + LAST_DAY + "\n", ""), ":15: tokens.ci: missing key \"expires\""),
                arguments(VALID + "  other: {sha256: " + HASH.toUpperCase(Locale.ROOT) + ", expires: 2027-01-01}\n",
                        ":18: tokens.other.sha256: same hash as token \"ci\""),
                arguments(with(HASH, "ab".repeat(31)), BAD_SHA256), arguments(with(HASH, "ab".repeat(33)), BAD_SHA256),
                arguments(with(HASH, "xy".repeat(32)), BAD_SHA256), arguments(with(LAST_DAY, "31.12.2027"), BAD_DATE),
                arguments(with(LAST_DAY, "2027-02-30"), BAD_DATE), arguments(with(LAST_DAY, "+12027-12-31"), BAD_DATE),

                // The UI
                arguments(VALID + "ui: nucleus.example.org\n", ":18: ui: must be a mapping"),
                arguments(VALID + "ui: {}\n", ":18: ui: must not be empty"),
                arguments(VALID + "ui: {proofSha256: " + HASH + "}\n", ":18: ui: missing key \"host\""),
                arguments(VALID + "ui: {host: " + UI_HOST + "}\n", ":18: ui: missing key \"proofSha256\""),
                arguments(VALID + UI + "  proof: x\n", ":21: ui: unknown key; expected one of: host, proofSha256"),
                arguments(withUi(UI_HOST, "https://" + UI_HOST), BAD_UI_HOST),
                arguments(withUi(UI_HOST, UI_HOST + "/"), BAD_UI_HOST),
                arguments(withUi(UI_HOST, UI_HOST + "."), BAD_UI_HOST),
                arguments(withUi(HASH, "ab".repeat(31)), BAD_PROOF),
                arguments(withUi(HASH, "xy".repeat(32)), BAD_PROOF),
                arguments(withUi(UI_HOST, "npm.example.org"), TAKEN_UI_HOST),
                arguments(withUi(UI_HOST, "NPM.Example.org:443"), TAKEN_UI_HOST),
                arguments(withUi(UI_HOST, "npm.example.org:8443"), TAKEN_UI_HOST),
                arguments(withUi(UI_HOST, "npm.example.org").replace(PUBLIC_URL, "https://npm.example.org:8443/"),
                        TAKEN_UI_HOST),
                // Of the second repository
                arguments(withUi(UI_HOST, "npm.example.org").replace("repositories:\n", FIRST_REPOSITORY),
                        TAKEN_UI_HOST.replace(":19:", ":25:")),

                // Access
                arguments(with(ACCESS, ""), ":2: repositories.npm: missing key \"access\""),
                arguments(with("[ci]", "ci"), BAD_ACCESS + ": must be a list"),
                arguments(with("[ci]", "[]"), BAD_ACCESS + ": must not be empty"),
                arguments(with("[ci]", "[ci, other]"), BAD_ACCESS + "[1]: must be anonymous or the name of a token"),
                arguments(with("[ci]", "[ci, ci]"), BAD_ACCESS + "[1]: listed twice"),
                arguments(with("[ci]", "[ci, anonymous]"), BAD_ACCESS + ": must name anonymous alone or only tokens"),
                arguments(with("[ci]", "[anonymous]"), BAD_ACCESS + LOGIN_OPENED),
                arguments(with("[ci]", "[anonymous]").replace(PASSWORD, DECLARED.replace("true", "false")),
                        ":11: repositories.npm.access" + LOGIN_OPENED),
                // The login of a second mirror counts as much
                arguments(
                        with("[ci]", "[anonymous]").replace("- url: " + UPSTREAM_URL,
                                "- url: https://mirror.example.org/\n      - url: " + UPSTREAM_URL),
                        ":11: repositories.npm.access" + LOGIN_OPENED),
                // One login that declares it does not speak for the other
                arguments(with("[ci]", "[anonymous]").replace(PASSWORD,
                        DECLARED + "\n      - url: https://mirror.example.org/\n        credentials: {username: bob, "
                                + "password: " + PASSWORD + "}"),
                        ":13: repositories.npm.access" + LOGIN_OPENED),
                arguments(with(PASSWORD, DECLARED.replace("true", "yes")),
                        ":10: repositories.npm.upstreams[0].credentials.readsOnlyPublic: must be true or false"));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', textBlock = """
            nucleus.example.org,      nucleus.example.org
            Nucleus.Example.ORG:443,  nucleus.example.org
            nucleus.example.org:8443, nucleus.example.org:8443
            "'[2001:DB8::1]:443'",    [2001:db8::1]
            """)
    void readsTheUi(final String written, final String stored) throws IOException {
        assertEquals(Optional.of(new Ui(URI.create("https://" + stored), new Digest(DigestAlgorithm.SHA256, HASH))),
                this.load(withUi(UI_HOST, written)).ui());
    }

    @Test
    void hasNoUiByDefault() throws IOException {
        assertEquals(Optional.empty(), this.load(VALID).ui());
    }

    @ParameterizedTest
    @CsvSource({ "1 MiB, 1048576", "007 MiB, 7340032", "20 GiB, 21474836480", "3 TiB, 3298534883328",
            "8388607 TiB, 9223370937343148032" })
    void readsSizesInBinaryUnits(final String written, final long bytes) throws IOException {
        final var config = this.load(with(QUOTA, written).replace(FORMAT, "format: npm\n    quota: " + written));
        assertEquals(new Store(Path.of(DIRECTORY), bytes), config.store());
        assertEquals(Optional.of(bytes), config.repositories().getFirst().quota());
        assertEquals(bytes, this.load(VALID + "limits:\n  pypiPages: " + written + "\n").limits().pypiPages());
    }

    /** Two tokens, a hash in upper case, and a last day long gone. */
    @Test
    void loadsExpiredTokenAndAccess() throws IOException {
        final var yaml =
                VALID.replace("[ci]", "[ci, old]") + "  old: {sha256: " + "CD".repeat(32) + ", expires: 2000-01-01}\n";
        final var config = this.load(yaml);
        assertEquals(List.of(token("ci", HASH, LAST_DAY), token("old", "cd".repeat(32), "2000-01-01")),
                config.tokens());
        assertEquals(Set.of("ci", "old"), config.repositories().getFirst().access());
    }

    @Test
    void needsNoTokensForAnonymousRepository() throws IOException {
        final var yaml = REPOSITORIES.substring(0, REPOSITORIES.indexOf("        credentials:"))
                + "    access: [anonymous]\n" + STORE;
        final var config = this.load(yaml);
        assertEquals(List.of(), config.tokens());
        assertTrue(config.repositories().getFirst().isAnonymous());
    }

    @Test
    void opensRepositoryToAllWithLoginThatReadsOnlyPublic() throws IOException {
        final var config = this.load(with("[ci]", "[anonymous]").replace(PASSWORD, DECLARED));
        assertTrue(config.repositories().getFirst().isAnonymous());
        assertTrue(upstreamOf(config).credentials().orElseThrow().readsOnlyPublic());
        assertFalse(upstreamOf(this.load(VALID)).credentials().orElseThrow().readsOnlyPublic());
    }

    @Test
    void leavesRepositoryWithoutQuota() throws IOException {
        assertEquals(Optional.empty(), this.load(VALID).repositories().getFirst().quota());
    }

    @ParameterizedTest
    @ValueSource(strings = { "200", "200GiB", "200  GiB", "200 GB", "200 gib", "200 KiB", "0 GiB", "00 MiB", "-1 GiB",
            "+1 GiB", "1.5 GiB", "1e3 MiB", "GiB", "0 MiB", "64", "64 MB" })
    void refusesSize(final String size) throws IOException {
        assertEquals(this.file + BAD_QUOTA + BAD_SIZE, this.loadInvalid(with(QUOTA, "'" + size + "'")).getMessage());
        assertEquals(this.file + ":19: limits.pypiPages: " + BAD_SIZE,
                this.loadInvalid(VALID + "limits:\n  pypiPages: '" + size + "'\n").getMessage());
    }

    /** The first does not fit a {@code long} in bytes, the second not even as a number. */
    @ParameterizedTest
    @ValueSource(strings = { "8388608 TiB", "9223372036854775808 MiB" })
    void refusesSizeThatOverflows(final String size) throws IOException {
        assertEquals(this.file + BAD_QUOTA + "is too large", this.loadInvalid(with(QUOTA, size)).getMessage());
        assertEquals(this.file + ":19: limits.pypiPages: is too large",
                this.loadInvalid(VALID + "limits:\n  pypiPages: " + size + "\n").getMessage());
    }

    @Test
    void refreshesByDefaultAfterTenMinutesAllowsSevenDaysMoreAndStopsWhatWasRemoved() throws IOException {
        assertEquals(new Freshness(Duration.ofMinutes(10), Duration.ofDays(7), false),
                this.load(VALID).repositories().getFirst().freshness());
    }

    @ParameterizedTest
    @CsvSource({ "0 seconds, PT0S", "1 second, PT1S", "1 seconds, PT1S", "90 second, PT1M30S", "1 minute, PT1M",
            "45 minutes, PT45M", "1 hour, PT1H", "36 hours, PT36H", "1 day, P1D", "0 days, PT0S", "007 days, P7D",
            "9999 days, P9999D" })
    void readsEachDurationFromItsOwnKey(final String written, final Duration duration) throws IOException {
        assertEquals(new Freshness(duration, Duration.ofDays(7), false),
                this.load(withRepositoryKey("ttl: " + written)).repositories().getFirst().freshness());
        assertEquals(new Freshness(Duration.ofMinutes(10), duration, false),
                this.load(withRepositoryKey("maxStale: " + written)).repositories().getFirst().freshness());
    }

    @ParameterizedTest
    @CsvSource({ "stop, false", "keep, true" })
    void readsWhatToDoWithRemovedContent(final String written, final boolean kept) throws IOException {
        assertEquals(new Freshness(Duration.ofMinutes(10), Duration.ofDays(7), kept),
                this.load(withRepositoryKey("whenRemoved: " + written)).repositories().getFirst().freshness());
    }

    @ParameterizedTest
    @ValueSource(strings = { "10", "10minutes", "10  minutes", "10 minutes ", " 10 minutes", "10 min", "10 m",
            "10 Minutes", "10 weeks", "10 milliseconds", "10 minutess", "10000 seconds", "-1 minutes", "+1 minutes",
            "1.5 hours", "PT10M", "minutes", "1 hour 30 minutes" })
    void refusesDuration(final String duration) throws IOException {
        for (final var key : List.of("ttl", "maxStale")) {
            assertEquals(this.file + ":4: repositories.npm." + key + ": " + BAD_DURATION,
                    this.loadInvalid(withRepositoryKey(key + ": '" + duration + "'")).getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "Stop", "KEEP", "delete", "true", "'keep '" })
    void refusesWhatItCannotDoWithRemovedContent(final String written) throws IOException {
        assertEquals(this.file + ":4: repositories.npm.whenRemoved: " + BAD_REMOVAL,
                this.loadInvalid(withRepositoryKey("whenRemoved: " + written)).getMessage());
    }

    @Test
    void deniesNothingByDefault() throws IOException {
        final var config = this.load(VALID);
        assertEquals(Set.of(), config.deniedDigests());
        assertEquals(Set.of(), config.repositories().getFirst().deniedPaths());
    }

    @Test
    void readsDeniedDigestsInEitherCase() throws IOException {
        final var other = "f".repeat(64);
        final var yaml = VALID + "deniedDigests: [sha256:%s, sha256:%s, 'sha256:%s']%n".formatted(HEX,
                HEX.toUpperCase(Locale.ROOT), other);
        assertEquals(Set.of(new Digest(DigestAlgorithm.SHA256, HEX), new Digest(DigestAlgorithm.SHA256, other)),
                this.load(yaml).deniedDigests());
    }

    @ParameterizedTest
    @ValueSource(strings = { HEX, "sha256:" + HEX + "0", "sha256:0123", "SHA256:" + HEX, "sha512:" + HEX + HEX,
            "sha256-" + HEX, "org/example/lib" })
    void refusesDeniedDigest(final String digest) throws IOException {
        assertEquals(this.file + ":18: deniedDigests[0]: must be sha256: and 64 hex digits",
                this.loadInvalid(VALID + "deniedDigests: ['" + digest + "']\n").getMessage());
    }

    @ParameterizedTest
    @CsvSource({ "org/example/lib/1.4.2, org/example/lib/1.4.2", "org/example/lib/, org/example/lib",
            "left-pad, left-pad", "@example/lib, @example/lib",
            "library/app/manifests/sha256:ab, library/app/manifests/sha256:ab",
            "library/app/blobs/sha512:ab, library/app/blobs/sha512:ab",
            "simple/lib-1.0+cu118~1_x.whl, simple/lib-1.0+cu118~1_x.whl" })
    void readsDeniedPathWithoutTrailingSlash(final String written, final String path) throws IOException {
        // As maven, which refuses nothing that is a path.
        final var yaml = withRepositoryKey("deniedPaths: ['" + written + "']").replace(FORMAT, "format: maven");
        assertEquals(Set.of(path), this.load(yaml).repositories().getFirst().deniedPaths());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/org/example", "/", "org//example", "org/example//", "./org", "org/./lib", "org/lib/..",
            "..", "org/example/*", "org.example:lib:1.4.2", "https://repo.example.org/lib", "sha256:" + HEX,
            "org/exa\\u0007mple", "org/exa\\u0085mple", "org/exa\\u200Bmple", "org/exa\\u00A0mple", "org/lib ",
            "org/a org/b", "org/example/a\n      org/example/b", "org/example/lib#1", "org/example/1.?",
            "@example%2flib", "org\\\\example", "library/app:1.4.2", "library/app@sha256:" + HEX, "left-pad@1.4.2",
            "@example/lib@1.4.2", "example==1.4.2", "lib;1.4", "lib/ü", "lib/>=1.4" })
    void refusesDeniedPath(final String path) throws IOException {
        assertEquals(
                this.file + ":4: repositories.npm.deniedPaths[0]: must be a path within the repository, such as "
                        + "lib/1.4.2, without a leading slash, an empty or a dot segment, == or an @ within a "
                        + "segment, or a colon other than after /sha256 or /sha512, and of ASCII letters, digits and "
                        + "!$&'()+,-./:=@_~ only; a digest alone belongs in deniedDigests",
                this.loadInvalid(withRepositoryKey("deniedPaths: [\"" + path + "\"]")).getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "zope-interface", "a", "3to2/3to2-1.1.1.zip", "zope-interface/zope_interface-8.7.tar.gz",
            "zope-interface/Zope.Interface-3.0.zip/metadata", "zope-interface/-/json", "2048/2048-0.1+cu118.tar.gz",
            "2048/2048-0.1-py3-none-any.WHL", "3to2/3to2-1.1.1.txz", "zope-interface/-", "a/a-1.tlz", "a/a-1.tar.lz",
            "a/a-1.tar.lzma" })
    void readsDeniedPathOfPypi(final String path) throws IOException {
        final var yaml = withRepositoryKey("deniedPaths: ['" + path + "']").replace(FORMAT, "format: pypi");
        assertEquals(Set.of(path), this.load(yaml).repositories().getFirst().deniedPaths());
    }

    /** Such a rule would cover nothing, since the paths have the normalised name. Other formats have such paths. */
    @ParameterizedTest
    @ValueSource(strings = { "Zope-interface", "zope_interface", "zope.interface", "zope--interface", "-zope", "zope-",
            "@zope/interface", "Zope_Interface/zope_interface-8.7.tar.gz" })
    void refusesDeniedPathOfPypiThatIsNotNormalised(final String path) throws IOException {
        final var yaml = withRepositoryKey("deniedPaths: ['" + path + "']").replace(FORMAT, "format: maven");
        assertEquals(Set.of(path), this.load(yaml, _ -> {
        }).repositories().getFirst().deniedPaths());
        assertEquals(
                this.file + ":4: repositories.npm.deniedPaths[0]: must start with the project's name in lower "
                        + "case, with a single - in place of each run of -, _ and ., such as zope-interface",
                this.loadInvalid(yaml.replace("format: maven", "format: pypi")).getMessage());
    }

    /**
     * Such a rule would mostly cover nothing either: what follows the project is neither the pages nor ends as an
     * archive or an installer does. Maven's paths may.
     */
    @ParameterizedTest
    @ValueSource(strings = { "zope-interface/8.7", "zope-interface/v8.7", "zope-interface/8", "zope-interface/8.7/",
            "zope-interface/8.7rc1", "zope-interface/8.7.post1", "zope-interface/8.7-beta", "zope-interface/1!8.7",
            "zope-interface/8.7+cu118.d2", "zope-interface/8.7/zope_interface-8.7.tar.gz",
            "zope-interface/zope_interface-8.7", "simple/zope-interface",
            "zope-interface/zope_interface-8.7-py3-none-any.whl.metadata",
            "zope-interface/zope_interface-8.7.tar.gz.asc" })
    void refusesDeniedPathOfPypiWithoutFullFileName(final String path) throws IOException {
        final var yaml = withRepositoryKey("deniedPaths: ['" + path + "']").replace(FORMAT, "format: maven");
        assertEquals(Set.of(path.replaceFirst("/$", "")), this.load(yaml).repositories().getFirst().deniedPaths());
        assertEquals(
                this.file + ":4: repositories.npm.deniedPaths[0]: must have the name of an archive or an "
                        + "installer after the project's, such as zope-interface/zope_interface-8.7.tar.gz; a version "
                        + "or a part of a name covers no file, so deny each file of a version, or the project",
                this.loadInvalid(yaml.replace("format: maven", "format: pypi")).getMessage());
    }

    /** A row without a problem stands for {@link #BAD_URL}. */
    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', textBlock = """
            npm.example.org/,
            http://npm.example.org/,
            https:npm,
            https:///npm/,
            https://npm_js.example.org/,
            https://npm example.org/,
            https://npm.example.org:0/,
            https://npm.example.org:65536/,
            https://npm.example.org:port/,
            https://bob:pw@npm.example.org/,    "must not carry user info, a query or a fragment"
            https://npm.example.org/?a=b,       "must not carry user info, a query or a fragment"
            https://npm.example.org/#a,         "must not carry user info, a query or a fragment"
            https://npm.example.org/a%2Fb/,     "must have a plain host and a plain, normalized path"
            https://[fe80::1%25eth0]/,          "must have a plain host and a plain, normalized path"
            https://npm.example.org/a//b,       "must have a plain host and a plain, normalized path"
            https://npm.example.org/a;b/,       "must have a plain host and a plain, normalized path"
            https://npm.example.org/a/./b,      "must have a plain host and a plain, normalized path"
            https://npm.example.org/../a,       "must have a plain host and a plain, normalized path"
            https://npm.example.org/a/..,       "must have a plain host and a plain, normalized path"
            https://npm.example.org/ü/,         "must have a plain host and a plain, normalized path"
            """)
    void refusesUrl(final String url, final String problem) throws IOException {
        assertEquals(this.file + BAD_PUBLIC_URL + (problem == null ? BAD_URL : problem),
                this.loadInvalid(with(PUBLIC_URL, "'" + url + "'")).getMessage());
    }

    @Test
    void readsWhereTheIndexHasItsFilesIfNamed() throws IOException {
        final var pypi = with(FORMAT, "format: pypi");
        final var named = with(FORMAT, "format: pypi\n    artifactBaseUrl: HTTPS://Files.Example.org:443/packages");

        assertEquals(Optional.empty(), this.load(pypi).repositories().getFirst().artifactBaseUrl());
        assertEquals(Optional.of(URI.create("https://files.example.org/packages/")),
                this.load(named).repositories().getFirst().artifactBaseUrl());
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "PYPI")
    void refusesPlaceOfFilesForAnotherFormat(final Format format) throws IOException {
        final var yaml = with(FORMAT, "format: " + format + "\n    artifactBaseUrl: https://files.example.org/");

        assertEquals(this.file + ":4: repositories.npm.artifactBaseUrl: is of use only with the format pypi",
                this.loadInvalid(yaml).getMessage());
    }

    @ParameterizedTest
    @CsvSource({ "https://npm.example.org, https://npm.example.org/",
            "https://NPM.Example.org:443/Npm, https://npm.example.org/Npm/",
            "https://npm.example.org:1/, https://npm.example.org:1/",
            "https://npm.example.org:65535/..a/.b/c.., https://npm.example.org:65535/..a/.b/c../",
            "https://[::1]:443/, https://[::1]/", "HTTPS://npm.example.org/, https://npm.example.org/" })
    void storesUrlInOneForm(final String url, final String stored) throws IOException {
        final var repository = this.load(with(PUBLIC_URL, "'" + url + "'")).repositories().getFirst();
        assertEquals(stored, repository.publicUrl().toString());
    }

    @ParameterizedTest
    @CsvSource({ "https://m.example.org/v2/, https://o.example.org/",
            "https://o.example.org:8443/v2/, https://o.example.org/",
            "https://o.example.org/v2x/, https://o.example.org/", "https://o.example.org/a/v2/, https://o.example.org/",
            "https://o.example.org/v2/, https://o.example.org:8443/" })
    void allowsPathsThatNoOciRegistryTakes(final String url, final String registry) throws IOException {
        final var config =
                this.load(withRepositories(repository("first", "maven", url), repository("second", "oci", registry)));
        assertEquals(url, config.repositories().get(1).publicUrl().toString());
    }

    @Test
    void takesLabelAsLongAsDnsDoes() throws IOException {
        final var host = "a".repeat(63) + ".example.org";
        final var yaml = with(PUBLIC_URL, "https://" + host + "/").replace(UPSTREAM_URL,
                "https://" + host + "/upstream/\n        allowedHosts: ['" + host + "', '[::1]:8443']");

        final var repository = this.load(yaml).repositories().getFirst();

        assertEquals(host, repository.publicUrl().getHost());
        assertEquals(host, repository.upstreams().getFirst().url().getHost());
        assertEquals(Set.of(host, "[::1]:8443"), repository.upstreams().getFirst().allowedHosts());
    }

    @Test
    void reportsUnreadableFile() throws IOException {
        final var missing =
                assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file, ENVIRONMENT, Assertions::fail));
        assertEquals(this.file + ": cannot be read", missing.getMessage());
        assertInstanceOf(NoSuchFileException.class, missing.getCause());

        Files.write(this.file, "repositories: ü".getBytes(StandardCharsets.ISO_8859_1));
        final var latin =
                assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file, ENVIRONMENT, Assertions::fail));
        assertEquals(this.file + ": cannot be read", latin.getMessage());
        assertInstanceOf(MalformedInputException.class, latin.getCause());
    }

    @ParameterizedTest
    @ValueSource(strings = { "s3cret", "s3cret\n", "s3cret\r\n" })
    void readsSecretFileWithoutItsLineBreak(final String content) throws IOException {
        assertEquals("s3cret", passwordOf(this.load(this.withSecretFile(content))).reveal());
    }

    @ParameterizedTest
    @CsvSource({ "'', the secret is empty", "'\n', the secret is empty", "'s3cret\n\n', " + UNSAFE_SECRET,
            "'s3\ncret', " + UNSAFE_SECRET, "'\uFEFFs3cret', " + UNSAFE_SECRET })
    void refusesSecretFile(final String content, final String problem) throws IOException {
        assertEquals(this.file + BAD_PASSWORD + ".file: " + problem,
                this.loadInvalid(this.withSecretFile(content)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', textBlock = """
            no,     no
            5,      5
            1.5,    1.5
            true,   true
            '~',    ~
            'null', null
            """)
    void loadsScalarAsText(final String written, final String username) throws IOException {
        final var config = this.load(with("username: bob", "username: " + written));
        assertEquals(username,
                config.repositories().getFirst().upstreams().getFirst().credentials().orElseThrow().username());
    }

    @Test
    void neverShowsResolvedSecret() throws IOException {
        final var config = this.load(VALID);
        assertEquals("hunter2", passwordOf(config).reveal());
        assertFalse(config.toString().contains("hunter2"), config::toString);
    }

    @ParameterizedTest
    @MethodSource
    void neverQuotesValue(final String yaml) throws IOException {
        final var trace = new StringWriter();
        final var warnings = new ArrayList<String>();
        this.loadInvalid(yaml, warnings::add).printStackTrace(new PrintWriter(trace, true));
        final var said = trace + String.join("\n", warnings);
        assertFalse(said.contains("hunter2"), said);
        assertFalse(said.contains("FFFFFFFF"), said);
    }

    static Stream<String> neverQuotesValue() {
        final var passwords = Stream.of("hunter2", "'hunter2'", "!secret hunter2", "&hunter2 x", "*hunter2",
                "[hunter2]", "{hunter2}", "{hunter2: }", "{password: hunter2}", "{env: hunter2}", "{env: [hunter2]}",
                "{file: hunter2}", "{file: /hunter2}", "{file: \"/hunter2\\0\"}", "{env: hunter2, file: hunter2}",
                "{env: hunter2", "hunter2: x", "\"hunter2", "\"hunter2\\q\"", "hunter2\u0007", "@hunter2",
                "{hunter2: a, hunter2: b}", "\"hunter2\\UFFFFFFFF\"");
        final var urls = List.of("https://bob:hunter2@npm.example.org/", "https://hunter2@npm_js.example.org/",
                "https://bob:hunter2 @npm.example.org/", "https://npm.example.org/?token=hunter2",
                "https://npm.example.org/%hunter2", "https://npm.example.org:hunter2/");
        final var credentials = Stream.of("{username: u, password: AAA,hunter2}", "{hunter2}")
                .map(value -> VALID.substring(0, VALID.indexOf("credentials:")) + "credentials: " + value + "\n");
        final var hosts = Stream.of("hunter2", "[https://hunter2]", "[hunter2/x]", "['hunter2 x']", "[bob@hunter2]",
                "[hunter2:x]", "[[hunter2]]").map(value -> withKey("allowedHosts: " + value));
        final var tokenHosts = Stream.of("https://hunter2", "hunter2/x", "'hunter2 x'", "bob@hunter2", "[hunter2]")
                .map(value -> withKey("tokenHost: " + value));
        final var paths = Stream.of("hunter2", "[hunter2]", "['/hunter2 x']", "[/hunter2?]", "[/a/../hunter2]",
                "[[/hunter2]]", "{hunter2: x}").map(value -> withKey("credentialPaths: " + value));
        final var ranges = Stream.of("hunter2", "[hunter2]", "[hunter2/8]", "[10.0.0.0/hunter2]", "[[hunter2]]")
                .map(value -> withKey("privateAddresses: " + value));
        final var authorities = Stream.of("hunter2", "/hunter2", "\"/hunter2\\0\"", "[hunter2]")
                .map(value -> withKey("caFile: " + value));
        final var declarations =
                Stream.of("hunter2", "[hunter2]").map(value -> with(PASSWORD, DECLARED.replace("true", value)));
        final var store = Stream.of(with(DIRECTORY, "hunter2"), with(DIRECTORY, "\"/hunter2\\0\""),
                with(QUOTA, "hunter2"), with(QUOTA, "hunter2 GiB"), with("quota:", "hunter2:"));
        final var tokens = Stream.of(with(HASH, "nucleus_hunter2"), with(HASH, "hunter2"), with(LAST_DAY, "hunter2"),
                with(LAST_DAY, "hunter2-01"), with("[ci]", "[hunter2]"), with("[ci]", "hunter2"),
                with("sha256:", "hunter2:"));
        final var freshness =
                Stream.of("ttl: hunter2", "ttl: 1 hunter2", "maxStale: hunter2 days", "maxStale: [hunter2]",
                        "whenRemoved: hunter2", "whenRemoved: {hunter2: x}").map(ConfigLoaderTest::withRepositoryKey);
        // The last warns about its rule and then stops at a later key.
        final var denied = Stream.of(
                Stream.of("hunter2", "[sha256:hunter2]", "[[hunter2]]")
                        .map(value -> VALID + "deniedDigests: " + value + "\n"),
                Stream.of("hunter2", "[/hunter2]", "['hunter2*']", "['bob:hunter2']", "[{hunter2: x}]", "[lib/hunter2]")
                        .map(value -> withRepositoryKey("deniedPaths: " + value)),
                Stream.of(withRepositoryKey("deniedPaths: [hunter2.x]").replace(FORMAT, "format: maven")
                        + "deniedDigests: hunter2\n"))
                .flatMap(rows -> rows);
        final var ui = Stream.of(VALID + "ui: hunter2\n", VALID + "ui: {hunter2: x}\n",
                withUi(UI_HOST, "https://hunter2"), withUi(UI_HOST, "bob@hunter2"), withUi(UI_HOST, "[hunter2]"),
                withUi(HASH, "hunter2"), withUi(HASH, "nucleus_ui_hunter2"),
                withUi(UI_HOST, "hunter2").replace(PUBLIC_URL, "https://hunter2/"));
        final var downloads = Stream
                .of("hunter2", "[hunter2]", "{hunter2: 1}", "{total: hunter2}", "{perUpstream: [hunter2]}",
                        "{perClient: {hunter2: 1}}", "{perClientWhenIdle: 1 hunter2}")
                .map(value -> VALID + "downloads: " + value + "\n");
        final var limits = Stream
                .of("hunter2", "[hunter2]", "{hunter2: 1}", "{lookUps: hunter2}", "{lookUps: [hunter2]}",
                        "{pypiPages: hunter2}", "{pypiPages: hunter2 MiB}", "{pypiPages: [hunter2]}")
                .map(value -> VALID + "limits: " + value + "\n");
        final var places = Stream.concat(Stream.of(withRepositoryKey("artifactBaseUrl: https://hunter2/")),
                urls.stream().map(url -> withRepositoryKey("artifactBaseUrl: " + url).replace(FORMAT, "format: pypi")));
        return Stream.of(places, downloads, limits, ui, tokens, denied, hosts, tokenHosts, paths, ranges, authorities,
                passwords.map(password -> with(PASSWORD, password)), credentials, declarations, store, freshness,
                urls.stream().flatMap(url -> Stream.of(with(PUBLIC_URL, url), with(UPSTREAM_URL, url))))
                .flatMap(rows -> rows);
    }

    @ParameterizedTest
    @ValueSource(strings = { "hunter2", "-----BEGIN CERTIFICATE-----\nhunter2\n-----END CERTIFICATE-----\n",
            "-----BEGIN PRIVATE KEY-----\naHVudGVyMg==\n-----END PRIVATE KEY-----\n" })
    void neverQuotesCaFile(final String content) throws IOException {
        final var authorities = Files.writeString(this.directory.resolve("ca.pem"), content);
        final var trace = new StringWriter();
        this.loadInvalid(withKey("caFile: " + authorities)).printStackTrace(new PrintWriter(trace, true));
        assertFalse(trace.toString().contains("hunter2"), trace::toString);
        assertFalse(trace.toString().contains("aHVudGVyMg"), trace::toString);
    }

    /** The empty list would mean the public CAs. This is a PKCS #7 bundle with neither certificates nor CRLs. */
    @Test
    void refusesBundleWithoutCertificates() throws IOException {
        final var bundle = Files.writeString(this.directory.resolve("ca.pem"),
                "-----BEGIN PKCS7-----\nMCMGCSqGSIb3DQEHAqAWMBQCAQExADALBgkqhkiG9w0BBwExAA==\n-----END PKCS7-----\n");
        assertEquals(this.file + BAD_CA + NO_PEM, this.loadInvalid(withKey("caFile: " + bundle)).getMessage());
    }

    @Test
    void loadsCertificates() throws IOException, GeneralSecurityException {
        final var expected = publicAuthorities().subList(0, 2);
        final var pem = new StringBuilder();
        for (final var certificate : expected) {
            pem.append("subject: a comment\n-----BEGIN CERTIFICATE-----\n")
                    .append(Base64.getMimeEncoder().encodeToString(certificate.getEncoded()))
                    .append("\n-----END CERTIFICATE-----\n");
        }
        final var authorities = Files.writeString(this.directory.resolve("ca.pem"), pem);
        assertEquals(expected, upstreamOf(this.load(withKey("caFile: " + authorities))).authorities());
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', textBlock = """
            "[Files.Example.ORG]",                        files.example.org
            "['files.example.org:443']",                  files.example.org
            "[FILES.example.org:8443]",                   files.example.org:8443
            "[files.example.org:1, 'files.example.org:65535']", files.example.org:1 files.example.org:65535
            "['[2001:DB8::1]:443']",                      [2001:db8::1]
            "[files.example.org, FILES.example.org:443]", files.example.org
            """)
    void storesAllowedHostsInOneForm(final String written, final String stored) throws IOException {
        assertEquals(Set.of(stored.split(" ")),
                upstreamOf(this.load(withKey("allowedHosts: " + written))).allowedHosts());
    }

    @ParameterizedTest
    @CsvSource({ "https://pypi.org/, files.pythonhosted.org", "https://PyPI.org:443/, files.pythonhosted.org",
            "https://registry-1.docker.io/, production.cloudfront.docker.com",
            "https://ghcr.io/, pkg-containers.githubusercontent.com",
            "https://public.ecr.aws/, d2glxqk2uabbnd.cloudfront.net",
            "https://registry.gitlab.com/, cdn.registry.gitlab-static.net",
            "https://quay.io/, cdn.quay.io cdn01.quay.io cdn02.quay.io cdn03.quay.io cdn04.quay.io cdn05.quay.io "
                    + "cdn06.quay.io",
            "https://plugins.gradle.org/m2/, plugins-artifacts.gradle.org repo.maven.apache.org",
            "https://repo.maven.apache.org/maven2/, ''", "https://registry.k8s.io/, ''",
            "https://pypi.org.example.org/, ''" })
    void knownRegistriesHaveTheirDownloadHosts(final String url, final String hosts) throws IOException {
        assertEquals(hosts.isEmpty() ? Set.of() : Set.of(hosts.split(" ")),
                upstreamOf(this.load(with(UPSTREAM_URL, url))).allowedHosts());
    }

    @Test
    void listReplacesTheKnownHosts() throws IOException {
        final var yaml = with(UPSTREAM_URL, "https://pypi.org/\n        allowedHosts: [files.example.org]");
        assertEquals(Set.of("files.example.org"), upstreamOf(this.load(yaml)).allowedHosts());
    }

    /** The host of the URL, unless the registry is known to use another or the key names one. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            https://registry.example.org/          | ''                        | registry.example.org
            https://Registry.Example.org:443/a/    | ''                        | registry.example.org
            https://registry.example.org:8443/     | ''                        | registry.example.org:8443
            https://[2001:DB8::1]/                 | ''                        | [2001:db8::1]
            https://registry-1.docker.io/          | ''                        | auth.docker.io
            https://Registry-1.Docker.io:443/      | ''                        | auth.docker.io
            https://registry-1.docker.io.example/  | ''                        | registry-1.docker.io.example
            https://registry-1.docker.io/          | registry-1.docker.io      | registry-1.docker.io
            https://registry.gitlab.com/           | ''                        | gitlab.com
            https://registry.example.org/          | Auth.Example.org:443      | auth.example.org
            https://registry.example.org/          | auth.example.org:5001     | auth.example.org:5001
            """)
    void namesTheHostOfTheTokenService(final String url, final String key, final String tokenHost) throws IOException {
        final var more = key.isEmpty() ? "" : "\n        tokenHost: " + key;

        assertEquals(tokenHost, upstreamOf(this.load(with(UPSTREAM_URL, url + more))).tokenHost());
    }

    @Test
    void namesNoCredentialPathsByDefault() throws IOException {
        assertEquals(Set.of(), upstreamOf(this.load(VALID)).credentialPaths());
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', textBlock = """
            "[/api/v4/projects/, /files]", /api/v4/projects/ /files/
            "[/files, /files/]",           /files/
            "[/]",                         /
            "['/.a/..b/c..']",             /.a/..b/c../
            "['/~u/@s/a-b_c.d/!$&()+,:=']", "/~u/@s/a-b_c.d/!$&()+,:=/"
            """)
    void storesCredentialPathsWithTrailingSlash(final String written, final String stored) throws IOException {
        assertEquals(Set.of(stored.split(" ")),
                upstreamOf(this.load(withKey("credentialPaths: " + written))).credentialPaths());
    }

    @Test
    void permitsNothingPrivateByDefault() throws IOException {
        final var upstream = upstreamOf(this.load(VALID));
        assertEquals(List.of(), upstream.privateAddresses());
        assertEquals(List.of(), upstream.authorities());
    }

    @Test
    void loadsPrivateAddresses() throws IOException {
        final var yaml = withKey("privateAddresses: [192.168.1.0/24, '::1/128', 127.0.0.0/8, 'fd00::/8']");
        assertEquals(
                Stream.of("192.168.1.0/24", "::1/128", "127.0.0.0/8", "fd00::/8").map(AddressRange::parse).toList(),
                upstreamOf(this.load(yaml)).privateAddresses());
    }

    /** Each level names the one before it several times: few lines, but width^levels nodes if aliases are followed. */
    @ParameterizedTest
    @CsvSource({ "2, 24, ':2: repositories.a0: must not use an anchor or an alias'",
            "10, 60, ': cannot be parsed as YAML'" })
    void refusesAliasExpansion(final int width, final int levels, final String problem) throws IOException {
        final var bomb = IntStream.rangeClosed(1, levels).mapToObj(
                level -> "  a%d: &a%d [%s]\n".formatted(level, level, ("*a" + (level - 1) + ", ").repeat(width)))
                .collect(Collectors.joining("", "repositories:\n  a0: &a0 [x]\n", ""));
        assertEquals(this.file + problem, this.loadInvalid(bomb).getMessage());
    }

    @Test
    void hasDefaultPlacesAndLimitsThatTheFileCanSet() throws IOException {
        assertEquals(new Downloads(32, 16, 8, 12), this.load(VALID).downloads());
        final var lookUps = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        assertEquals(new Limits(lookUps, 64L << 20), this.load(VALID).limits());
        assertEquals(new Limits(9999, 64L << 20), this.load(VALID + "limits:\n  lookUps: 9999\n").limits());
        assertEquals(new Limits(lookUps, 3L << 30), this.load(VALID + "limits:\n  pypiPages: 3 GiB\n").limits());
    }

    @ParameterizedTest
    @CsvSource({ "total: 1, 1, 16, 8, 12", "perUpstream: 9999, 32, 9999, 8, 12", "perClient: 20, 32, 16, 20, 12",
            "perClientWhenIdle: 2, 32, 16, 8, 2" })
    void readsEachNumberOfPlacesFromItsOwnKey(final String line, final int total, final int perUpstream,
            final int perClient, final int perClientWhenIdle) throws IOException {
        assertEquals(new Downloads(total, perUpstream, perClient, perClientWhenIdle),
                this.load(VALID + "downloads:\n  " + line + "\n").downloads());
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "10000", "-1", "+1", "08", "1.5", "1e3", "many" })
    void refusesNumberOfPlaces(final String written) throws IOException {
        for (final var key : List.of("total", "perUpstream", "perClient", "perClientWhenIdle")) {
            assertEquals(this.file + ":19: downloads." + key + ": " + BAD_COUNT,
                    this.loadInvalid(VALID + "downloads:\n  " + key + ": " + written + "\n").getMessage());
        }
        assertEquals(this.file + ":19: limits.lookUps: " + BAD_COUNT,
                this.loadInvalid(VALID + "limits:\n  lookUps: " + written + "\n").getMessage());
    }

    @Test
    void loadsExample() {
        final var config = ConfigLoader.load(EXAMPLE, Map.of("NPM_INTERNAL_TOKEN", "hunter2"), Assertions::fail);
        assertEquals(List.of("maven", "npm", "npm-internal", "pypi", "dockerhub", "ghcr", "quay", "k8s", "nvd", "p2",
                "apt", "internal"), config.repositories().stream().map(Repository::name).toList());
        final var maven = config.repositories().getFirst();
        assertEquals(Format.MAVEN, maven.format());
        assertEquals(List.of("https://repo.maven.apache.org/maven2/", "https://maven-mirror.example.net/maven2/"),
                maven.upstreams().stream().map(upstream -> upstream.url().toString()).toList());
        assertTrue(maven.upstreams().getFirst().credentials().isEmpty());
        assertTrue(config.repositories().get(4).upstreams().getFirst().credentials().isEmpty());
        assertEquals("auth.docker.io", config.repositories().get(4).upstreams().getFirst().tokenHost());
        assertEquals(Set.of("/api/v4/projects/42/packages/npm/", "/api/v4/projects/43/packages/npm/"),
                config.repositories().get(2).upstreams().getFirst().credentialPaths());
        final var nvd = config.repositories().get(8);
        assertEquals(Format.NVD, nvd.format());
        assertEquals(List.of("https://nvd.nist.gov/feeds/json/cve/2.0/"),
                nvd.upstreams().stream().map(upstream -> upstream.url().toString()).toList());
        assertEquals(Optional.of(5L << 30), nvd.quota());
        final var p2 = config.repositories().get(9);
        assertEquals(Format.P2, p2.format());
        assertEquals(Set.of("plugins/org.example.compromised", "features/org.example.compromised.feature/1.4.2"),
                p2.deniedPaths());
        final var apt = config.repositories().get(10);
        assertEquals(Format.APT, apt.format());
        assertEquals(Set.of("libcompromised1", "compromised-tool/1.4.2-1"), apt.deniedPaths());
        final var internal = config.repositories().getLast().upstreams().getFirst();
        assertEquals(Set.of("files.example.org"), internal.allowedHosts());
        assertEquals(List.of(AddressRange.parse("192.168.1.20/32")), internal.privateAddresses());
        assertEquals(new Store(Path.of("/var/lib/nucleus"), 200L << 30), config.store());
        assertEquals(new Downloads(32, 16, 8, 12), config.downloads());
        assertEquals(Limits.DEFAULTS, config.limits());
        assertEquals(Optional.of(20L << 30), maven.quota());
        assertEquals(List.of(token("ci", "0".repeat(64), LAST_DAY)), config.tokens());
        assertEquals(
                Optional.of(
                        new Ui(URI.create("https://" + UI_HOST), new Digest(DigestAlgorithm.SHA256, "0".repeat(64)))),
                config.ui());
        assertEquals(
                List.of("anonymous", "anonymous", "ci", "anonymous", "anonymous", "anonymous", "anonymous", "anonymous",
                        "anonymous", "anonymous", "anonymous", "ci"),
                config.repositories().stream().map(repository -> String.join(" ", repository.access())).toList());
        assertEquals(new Freshness(Duration.ofMinutes(10), Duration.ofDays(7), false), maven.freshness());
        assertEquals(Set.of("org/example/compromised-lib/1.4.2"), maven.deniedPaths());
        assertEquals(new Freshness(Duration.ofHours(1), Duration.ofDays(7), false),
                config.repositories().get(4).freshness());
        assertEquals(Set.of("example-org/compromised-image", "example-org/example-image/manifests/1.4.2"),
                config.repositories().get(6).deniedPaths());
        assertEquals(Set.of(
                new Digest(DigestAlgorithm.SHA256, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")),
                config.deniedDigests());
    }

    /** The login that the example has only as a comment, with the "# " taken out as the comment says. */
    @Test
    void loadsTheExampleWithItsLoginForDockerHub() throws IOException {
        final var yaml = Files.readString(EXAMPLE)
                .replaceAll("(?m)^( {8})# (credentials:$| {2}(?:username|password|readsOnlyPublic): .*$)", "$1$2");
        final var config = ConfigLoader.load(Files.writeString(this.file, yaml),
                Map.of("DOCKERHUB_TOKEN", "hunter2", "NPM_INTERNAL_TOKEN", "hunter3"), Assertions::fail);

        final var dockerHub = config.repositories().get(4);
        final var login = dockerHub.upstreams().getFirst().credentials().orElseThrow();
        assertEquals("example-user", login.username());
        assertEquals("hunter2", login.password().reveal());
        assertTrue(login.readsOnlyPublic());
        assertEquals(Set.of("anonymous"), dockerHub.access());
    }

    private static AccessToken token(final String name, final String hash, final String expires) {
        return new AccessToken(name, new Digest(DigestAlgorithm.SHA256, hash), LocalDate.parse(expires));
    }

    /** A repository of five lines, the third of which is its public URL. */
    private static String repository(final String name, final String format, final String publicUrl) {
        return """
                  %s:
                    format: %s
                    publicUrl: %s
                    upstreams: [{url: https://upstream.example.net/}]
                    access: [ci]
                """.formatted(name, format, publicUrl);
    }

    /** {@link #VALID} with further repositories, the first of which begins on line 11. */
    private static String withRepositories(final String first, final String second) {
        return REPOSITORIES + ACCESS + first + second + STORE + TOKENS;
    }

    private static String with(final String target, final String replacement) {
        return VALID.replace(target, replacement);
    }

    /** {@link #VALID} with the section {@link #UI}, in which {@code target} is replaced. */
    private static String withUi(final String target, final String replacement) {
        return VALID + UI.replace(target, replacement);
    }

    /** {@link #VALID} with one more key for its repository, on line 4. */
    private static String withRepositoryKey(final String line) {
        return with(FORMAT, FORMAT + "\n    " + line);
    }

    /** {@link #VALID} with one more key for its upstream, on line 7. */
    private static String withKey(final String line) {
        return with(UPSTREAM_URL, UPSTREAM_URL + "\n        " + line);
    }

    private static String withHost(final String host) {
        return withKey("allowedHosts: ['" + host + "']");
    }

    private static String withCredentialPath(final String path) {
        return withKey("credentialPaths: ['" + path + "']");
    }

    private static String withRange(final String range) {
        return withKey("privateAddresses: ['" + range + "']");
    }

    private static Upstream upstreamOf(final NucleusConfig config) {
        return config.repositories().getFirst().upstreams().getFirst();
    }

    private static Secret passwordOf(final NucleusConfig config) {
        return upstreamOf(config).credentials().orElseThrow().password();
    }

    /** The CAs the JVM trusts, as certificates to load. */
    private static List<X509Certificate> publicAuthorities() throws GeneralSecurityException {
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init((KeyStore) null);
        return List.of(((X509TrustManager) trust.getTrustManagers()[0]).getAcceptedIssuers());
    }

    private String withSecretFile(final String content) throws IOException {
        final var secret = Files.writeString(this.directory.resolve("secret"), content);
        return with(PASSWORD, "{file: '" + secret + "'}");
    }

    /** Fails on a warning. */
    private NucleusConfig load(final String yaml) throws IOException {
        return this.load(yaml, Assertions::fail);
    }

    private NucleusConfig load(final String yaml, final Consumer<String> warnings) throws IOException {
        return ConfigLoader.load(Files.writeString(this.file, yaml), ENVIRONMENT, warnings);
    }

    /** Fails on a warning. */
    private ConfigException loadInvalid(final String yaml) throws IOException {
        return this.loadInvalid(yaml, Assertions::fail);
    }

    private ConfigException loadInvalid(final String yaml, final Consumer<String> warnings) throws IOException {
        Files.writeString(this.file, yaml);
        return assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file, ENVIRONMENT, warnings));
    }
}
