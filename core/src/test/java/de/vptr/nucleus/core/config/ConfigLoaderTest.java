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
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ConfigLoaderTest {

    private static final String VALID = """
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
    private static final String FORMAT = "format: npm";
    private static final String PUBLIC_URL = "https://npm.example.org/";
    private static final String UPSTREAM_URL = "https://registry.npmjs.org/";
    private static final String PASSWORD = "{env: TOKEN}";

    private static final String BAD_FORMAT = ":3: repositories.npm.format: ";
    private static final String BAD_PUBLIC_URL = ":4: repositories.npm.publicUrl: ";
    private static final String BAD_PASSWORD = ":9: repositories.npm.upstreams[0].credentials.password";
    private static final String BAD_USERNAME = ":8: repositories.npm.upstreams[0].credentials.username: ";
    private static final String NOT_PLAIN_KEY =
            "has a key that is not a plain name: letters, digits and hyphens, starting with a letter or digit";
    private static final String BAD_TAG = "must not be null, carry a tag or use ${…}";
    private static final String BAD_NAME = "must not hold a colon or a control character";
    private static final String BAD_SYNTAX = ": cannot be parsed as YAML";
    private static final String UNSAFE_SECRET = "the secret holds a control character or a byte order mark";
    private static final String BAD_URL = "must be an https URL with a host and a valid port";

    private static final Map<String, String> ENVIRONMENT =
            Map.of("TOKEN", "hunter2", "EMPTY", "", "BROKEN", "a\nb", "MARKED", "\uFEFFhunter2");

    @TempDir
    private Path directory;
    private Path file;

    @BeforeEach
    void nameFile() {
        this.file = this.directory.resolve("nucleus.yaml");
    }

    @ParameterizedTest
    @MethodSource
    void reportsFirstProblem(final String yaml, final String problem) throws IOException {
        final var exception = this.loadInvalid(yaml);
        assertEquals(this.file + problem, exception.getMessage());
        assertNull(exception.getCause());
    }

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
                arguments("repository: {}\n", ":1: configuration: unknown key; expected one of: repositories"),
                arguments(with(FORMAT, "format: npm\n    ttl: 5"),
                        ":4: repositories.npm: unknown key; expected one of: format, publicUrl, upstreams"),
                arguments(with(FORMAT, ""), ":2: repositories.npm: missing key \"format\""),
                arguments(with("username: bob", ""),
                        ":7: repositories.npm.upstreams[0].credentials: missing key \"username\""),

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
                        BAD_FORMAT + "unknown format; expected one of: maven, npm, nvd, oci, p2, pypi"),
                arguments(VALID + """
                          copy:
                            format: npm
                            publicUrl: https://NPM.example.org:443
                            upstreams: [{url: https://registry.npmjs.org/}]
                        """, ":12: repositories.copy.publicUrl: same URL as repository \"npm\""),
                arguments(VALID + "      - url: https://registry.npmjs.org\n",
                        ":10: repositories.npm.upstreams[1].url: listed twice"),
                arguments(with(UPSTREAM_URL, "http://registry.npmjs.org/"),
                        ":6: repositories.npm.upstreams[0].url: " + BAD_URL),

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
                arguments(with(PASSWORD, "{file: \"/npm\\0\"}"),
                        BAD_PASSWORD + ".file: names a file that cannot be read (InvalidPathException)"));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', textBlock = """
            npm.example.org/,                   must be an https URL with a host and a valid port
            http://npm.example.org/,            must be an https URL with a host and a valid port
            https:npm,                          must be an https URL with a host and a valid port
            https:///npm/,                      must be an https URL with a host and a valid port
            https://npm_js.example.org/,        must be an https URL with a host and a valid port
            https://npm example.org/,           must be an https URL with a host and a valid port
            https://npm.example.org:0/,         must be an https URL with a host and a valid port
            https://npm.example.org:65536/,     must be an https URL with a host and a valid port
            https://npm.example.org:port/,      must be an https URL with a host and a valid port
            https://bob:pw@npm.example.org/,    "must not carry user info, a query or a fragment"
            https://npm.example.org/?a=b,       "must not carry user info, a query or a fragment"
            https://npm.example.org/#a,         "must not carry user info, a query or a fragment"
            https://npm.example.org/a%2Fb/,     "must have a plain host and a plain, normalized path"
            https://[fe80::1%25eth0]/,          "must have a plain host and a plain, normalized path"
            https://npm.example.org/a//b,       "must have a plain host and a plain, normalized path"
            https://npm.example.org/a/./b,      "must have a plain host and a plain, normalized path"
            https://npm.example.org/../a,       "must have a plain host and a plain, normalized path"
            https://npm.example.org/a/..,       "must have a plain host and a plain, normalized path"
            https://npm.example.org/ü/,         "must have a plain host and a plain, normalized path"
            """)
    void refusesUrl(final String url, final String problem) throws IOException {
        assertEquals(this.file + BAD_PUBLIC_URL + problem,
                this.loadInvalid(with(PUBLIC_URL, "'" + url + "'")).getMessage());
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

    @Test
    void reportsUnreadableFile() throws IOException {
        final var missing = assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file, ENVIRONMENT));
        assertEquals(this.file + ": cannot be read", missing.getMessage());
        assertInstanceOf(NoSuchFileException.class, missing.getCause());

        Files.write(this.file, "repositories: ü".getBytes(StandardCharsets.ISO_8859_1));
        final var latin = assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file, ENVIRONMENT));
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
        this.loadInvalid(yaml).printStackTrace(new PrintWriter(trace, true));
        assertFalse(trace.toString().contains("hunter2"), trace::toString);
        assertFalse(trace.toString().contains("FFFFFFFF"), trace::toString);
    }

    static Stream<String> neverQuotesValue() {
        final var passwords = Stream.of("hunter2", "'hunter2'", "!secret hunter2", "&hunter2 x", "*hunter2",
                "[hunter2]", "{hunter2}", "{hunter2: }", "{password: hunter2}", "{env: hunter2}", "{env: [hunter2]}",
                "{file: hunter2}", "{file: /hunter2}", "{file: \"/hunter2\\0\"}", "{env: hunter2, file: hunter2}",
                "{env: hunter2", "hunter2: x", "\"hunter2", "\"hunter2\\q\"", "hunter2\u0007", "@hunter2",
                "{hunter2: a, hunter2: b}", "\"hunter2\\UFFFFFFFF\"");
        final var urls = Stream.of("https://bob:hunter2@npm.example.org/", "https://hunter2@npm_js.example.org/",
                "https://bob:hunter2 @npm.example.org/", "https://npm.example.org/?token=hunter2",
                "https://npm.example.org/%hunter2", "https://npm.example.org:hunter2/");
        final var credentials = Stream.of("{username: u, password: AAA,hunter2}", "{hunter2}")
                .map(value -> VALID.substring(0, VALID.indexOf("credentials:")) + "credentials: " + value + "\n");
        return Stream
                .of(passwords.map(password -> with(PASSWORD, password)), credentials,
                        urls.flatMap(url -> Stream.of(with(PUBLIC_URL, url), with(UPSTREAM_URL, url))))
                .flatMap(rows -> rows);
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
    void loadsExample() {
        final var config =
                ConfigLoader.load(Path.of("../docs/nucleus.example.yaml"), Map.of("DOCKERHUB_TOKEN", "hunter2"));
        assertEquals(List.of("maven", "npm", "pypi", "dockerhub", "ghcr", "quay", "k8s"),
                config.repositories().stream().map(Repository::name).toList());
        final var maven = config.repositories().getFirst();
        assertEquals(Format.MAVEN, maven.format());
        assertEquals(List.of("https://repo.maven.apache.org/maven2/", "https://maven-mirror.example.net/maven2/"),
                maven.upstreams().stream().map(upstream -> upstream.url().toString()).toList());
        assertTrue(maven.upstreams().getFirst().credentials().isEmpty());
        final var login = config.repositories().get(3).upstreams().getFirst().credentials().orElseThrow();
        assertEquals("example-user", login.username());
        assertEquals("hunter2", login.password().reveal());
    }

    private static String with(final String target, final String replacement) {
        return VALID.replace(target, replacement);
    }

    private static Secret passwordOf(final NucleusConfig config) {
        return config.repositories().getFirst().upstreams().getFirst().credentials().orElseThrow().password();
    }

    private String withSecretFile(final String content) throws IOException {
        final var secret = Files.writeString(this.directory.resolve("secret"), content);
        return with(PASSWORD, "{file: '" + secret + "'}");
    }

    private NucleusConfig load(final String yaml) throws IOException {
        return ConfigLoader.load(Files.writeString(this.file, yaml), ENVIRONMENT);
    }

    private ConfigException loadInvalid(final String yaml) throws IOException {
        Files.writeString(this.file, yaml);
        return assertThrows(ConfigException.class, () -> ConfigLoader.load(this.file, ENVIRONMENT));
    }
}
