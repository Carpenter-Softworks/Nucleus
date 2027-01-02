package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.upstream.TestUpstream.asking;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.redirect;
import static de.vptr.nucleus.core.upstream.TestUpstream.response;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static de.vptr.nucleus.core.upstream.TestUpstream.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.parse.RefusedDocumentException;

/**
 * A registry as {@code up.test}, its token service as {@code auth.test} and a download host as {@code cdn.test}, each a
 * server of its own that answers as the test tells it to.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@SuppressWarnings("PMD.TooManyMethods") // one test for each step of the token flow and its failures, and their helpers
class TokenServiceTest {

    private static final String LOGIN = "Authorization: Basic dXNlcjpwYXNzd29yZA==\r\n";
    private static final String TOKEN = "Authorization: Bearer a-token\r\n";
    private static final String GOOD = "{\"token\":\"a-token\"}";
    private static final Optional<Credentials> USER =
            Optional.of(new Credentials("user", new Secret("password"), false));

    /** What the registry has to find in a request to accept its token. */
    private volatile String accepted = TOKEN;
    /** What the registry waits for before it answers a request without that token. */
    private volatile Runnable beforeRefusal = () -> {
    };
    /** What the token service waits for before it answers. */
    private volatile Runnable beforeToken = () -> {
    };
    /** The answers of the registry to a request with and without the token that it accepts. */
    private volatile String withToken = file("content");
    private volatile String withoutToken = "";
    private volatile String fromTokens = file(GOOD);
    private volatile String fromCdn = file("from the cdn");
    private volatile String fromRegistryToken = "";

    private TestUpstream registry;
    private TestUpstream tokens;
    private TestUpstream cdn;

    @BeforeEach
    void start() throws IOException {
        this.registry = TestUpstream.byHead((head, out) -> {
            if (!head.contains(this.accepted)) {
                this.beforeRefusal.run();
            }
            TestUpstream.send(out,
                    "/back".equals(TestUpstream.requested(head)) ? file("back")
                            : TestUpstream.requested(head).startsWith("/token") ? this.fromRegistryToken
                            : head.contains(this.accepted) ? this.withToken : this.withoutToken);
        });
        this.tokens = TestUpstream.byHead((head, out) -> {
            this.beforeToken.run();
            TestUpstream.send(out, this.fromTokens);
        });
        this.cdn = TestUpstream.byHead((head, out) -> TestUpstream.send(out, this.fromCdn));
        this.withoutToken = this.challenge(this.realm() + "\",service=\"a registry&co+");
    }

    @AfterEach
    void stop() throws IOException {
        this.registry.close();
        this.tokens.close();
        this.cdn.close();
    }

    private String realm() {
        return this.tokens.url("auth.test", "/token").toString();
    }

    private String challenge(final String realm) {
        return asking("Bearer realm=\"" + realm + "\"");
    }

    private Upstream upstream(final String tokenHost, final Optional<Credentials> login) {
        return new Upstream(this.registry.url("up.test", "/"), login, Set.of(), Set.of("cdn.test:" + this.cdn.port()),
                TestUpstream.loopback(), List.of(TestUpstream.certificate()), tokenHost);
    }

    /** With a login, and the token service at another host. */
    private Upstream upstream() {
        return this.upstream(this.tokenHost(), USER);
    }

    /** With a login, and the token service at the registry's own host. */
    private Upstream sharing() {
        return this.upstream("up.test:" + this.registry.port(), USER);
    }

    private static Mirrors mirrors(final Upstream... upstreams) throws GeneralSecurityException, IOException {
        return new Mirrors(List.of(upstreams), TestUpstream::clientOf, InstantSource.system());
    }

    private static final Mirrors.Question<String> READ = mirror -> {
        try (var answer = mirror.getForScope("repository:library/app:pull", "file", "text/plain", 100)) {
            return answer.status() + " " + text(answer);
        }
    };

    private String read(final Upstream upstream) throws IOException, GeneralSecurityException {
        try (var mirrors = mirrors(upstream)) {
            return mirrors.ask(READ);
        }
    }

    private <T extends IOException> T assertFails(final Class<T> type, final String message) {
        final var failure = assertThrows(type, () -> this.read(this.upstream()));
        assertEquals(type, failure.getClass(), failure.toString());
        assertEquals(message, failure.getMessage());
        return failure;
    }

    private String tokenHost() {
        return "auth.test:" + this.tokens.port();
    }

    /** The registry's 401 alone is no answer: whoever reads the health would think that the mirror works. */
    @ParameterizedTest
    @CsvSource({ "503, status 503", "403, status 403 to a request for a token" })
    void countsTheTokenServiceForTheHealthOfTheMirror(final int status, final String reason)
            throws IOException, GeneralSecurityException {
        final var at = Instant.parse("2026-12-27T00:00:00Z");
        final var host = "up.test:" + this.registry.port();
        this.fromTokens = status(status);
        try (var mirrors = new Mirrors(List.of(this.upstream()), TestUpstream::clientOf, InstantSource.fixed(at))) {
            assertThrows(IOException.class, () -> mirrors.ask(READ));
            final var failed = Optional.of(new MirrorHealth.Failure(at, this.tokenHost() + ": " + reason));
            assertEquals(List.of(new MirrorHealth(host, Optional.empty(), failed)), mirrors.health());

            this.fromTokens = file(GOOD);
            assertEquals("200 content", mirrors.ask(READ));
            assertEquals(List.of(new MirrorHealth(host, Optional.of(at), failed)), mirrors.health());
        }
    }

    /** The login to the registry and to the token service, then the token to the registry only. */
    @Test
    void asksForTokenAndSendsTheRequestOnceMore() throws IOException, GeneralSecurityException {
        assertEquals("200 content", this.read(this.upstream()));

        assertEquals(2, this.registry.requests().size());
        final var first = this.registry.requests().getFirst();
        final var second = this.registry.requests().getLast();
        assertTrue(first.startsWith("GET /file HTTP/1.1\r\n") && first.contains(LOGIN), first);
        assertTrue(second.startsWith("GET /file HTTP/1.1\r\n") && second.contains(TOKEN), second);
        assertTrue(second.contains("Accept: text/plain\r\n"), second);
        assertFalse(second.contains("Basic"), second);
        final var asked = this.tokens.requests().getFirst();
        assertEquals("/token?service=a%20registry%26co%2B&scope=repository%3Alibrary%2Fapp%3Apull",
                TestUpstream.requested(asked));
        assertTrue(asked.contains(LOGIN) && asked.contains("Accept: application/json\r\n"), asked);
        assertEquals(1, this.tokens.requests().size());
        assertEquals(0, this.cdn.connections());
    }

    @Test
    void sendsNoLoginWithoutOne() throws IOException, GeneralSecurityException {
        assertEquals("200 content", this.read(this.upstream(this.tokenHost(), Optional.empty())));

        assertFalse(this.registry.requests().getFirst().contains("Authorization"));
        assertFalse(this.tokens.requests().getFirst().contains("Authorization"));
    }

    @Test
    void namesNoServiceUnasked() throws IOException, GeneralSecurityException {
        this.withoutToken = this.challenge(this.realm());

        assertEquals("200 content", this.read(this.upstream()));

        assertEquals("/token?scope=repository%3Alibrary%2Fapp%3Apull",
                TestUpstream.requested(this.tokens.requests().getFirst()));
    }

    @ParameterizedTest
    @CsvSource({ "true, 1", "false, 2" })
    void opensSecondClientOnlyForAnotherHost(final boolean shared, final int expected)
            throws IOException, GeneralSecurityException {
        final var clients = new ArrayList<UpstreamClient>();
        final var mirrors = new Mirrors(List.of(shared ? this.sharing() : this.upstream()), upstream -> {
            clients.add(TestUpstream.clientOf(upstream));
            return clients.getLast();
        }, InstantSource.system());
        mirrors.close();

        assertEquals(expected, clients.size());
        assertTrue(clients.stream().allMatch(client -> client.connections().isClosed()));
    }

    @Test
    void closesTheFirstClientIfThatOfTheTokenServiceCannotBeMade() throws IOException, GeneralSecurityException {
        final var clients = new ArrayList<UpstreamClient>();
        final var refusal = new GeneralSecurityException("no second client");

        assertThrows(GeneralSecurityException.class, () -> new Mirrors(List.of(this.upstream()), upstream -> {
            if (!clients.isEmpty()) {
                throw refusal;
            }
            clients.add(TestUpstream.clientOf(upstream));
            return clients.getFirst();
        }, InstantSource.system()));

        assertTrue(clients.getFirst().connections().isClosed());
    }

    @Test
    void asksTheTokenServiceAtTheRegistrysOwnHost() throws IOException, GeneralSecurityException {
        this.withoutToken = this.challenge(this.registry.url("up.test", "/token").toString());
        // The registry answers the token request too, and tells it by its path.
        this.fromRegistryToken = file(GOOD);

        assertEquals("200 content", this.read(this.sharing()));

        assertEquals(3, this.registry.requests().size());
        assertTrue(this.registry.requests().get(1).startsWith("GET /token?scope="));
        assertTrue(this.registry.requests().get(1).contains(LOGIN));
        assertTrue(this.registry.requests().getLast().contains(TOKEN));
        assertEquals(0, this.tokens.connections());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = { "401 | ''", "401 | Basic realm=\"x\"", "401 | Basic realm=\"x\",,",
            "403 | Bearer realm=\"https://auth.test/token\"" })
    void handsOnAnswerThatAsksForNoToken(final int status, final String challenge)
            throws IOException, GeneralSecurityException {
        this.withoutToken = challenge.isEmpty() ? status(status)
                : response(status, "", "WWW-Authenticate: " + challenge, "Content-Length: 0");

        assertEquals(status + " ", this.read(this.upstream()));

        assertEquals(1, this.registry.requests().size());
        assertEquals(0, this.tokens.connections());
    }

    @Test
    void failsAtChallengeThatCannotBeRead() {
        this.withoutToken = asking("Bearer service=\"s\"");

        this.assertFails(IOException.class,
                "up.test:" + this.registry.port() + ": a Bearer challenge that cannot be read");

        assertEquals(0, this.tokens.connections());
    }

    /** A service spread over many lines, which the cache would keep as long as its token. */
    @Test
    void refusesChallengeLargerThanAllowed() {
        final var fields = new ArrayList<>(Collections.nCopies(90, "WWW-Authenticate: " + "s".repeat(8100)));
        fields.addFirst("WWW-Authenticate: Bearer realm=\"" + this.realm() + "\",service=\"");
        fields.add("WWW-Authenticate: \"");
        fields.add("Content-Length: 0");
        this.withoutToken = response(401, "", fields.toArray(String[]::new));

        this.assertFails(IOException.class,
                "up.test:" + this.registry.port() + ": a WWW-Authenticate field larger than allowed");

        assertEquals(1, this.registry.requests().size());
        assertEquals(0, this.tokens.connections());
    }

    @Test
    void endsAtSecondRefusal() throws IOException, GeneralSecurityException {
        this.withToken = this.withoutToken;

        assertEquals("401 ", this.read(this.upstream()));

        assertEquals(2, this.registry.requests().size());
        assertEquals(1, this.tokens.requests().size());
    }

    @Test
    void asksForNoTokenAtRefusalOfDownloadHost() throws IOException, GeneralSecurityException {
        this.withoutToken = redirect(307, this.cdn.url("cdn.test", "/blob").toString());
        this.fromCdn = this.challenge(this.realm());

        assertEquals("401 ", this.read(this.upstream()));

        assertEquals(1, this.registry.requests().size());
        assertEquals(1, this.cdn.requests().size());
        assertEquals(0, this.tokens.connections());
    }

    @Test
    void sendsTheTokenToNoDownloadHostNorAfterDetour() throws IOException, GeneralSecurityException {
        this.withToken = redirect(307, this.cdn.url("cdn.test", "/blob").toString());
        this.fromCdn = redirect(307, this.registry.url("up.test", "/back").toString());

        assertEquals("200 back", this.read(this.upstream()));

        assertEquals(3, this.registry.requests().size());
        assertFalse(this.cdn.requests().getFirst().contains("Authorization"));
        assertFalse(this.registry.requests().getLast().contains("Authorization"));
    }

    /** No connection to the realm, and so no login, whether the mirror's client could reach it or not. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            https://evil.test:AUTH/token       | evil.test:AUTH: a token realm at another host than tokenHost
            https://auth.test:1/token          | auth.test:1: a token realm at another host than tokenHost
            https://auth.test/token            | auth.test:443: a token realm at another host than tokenHost
            https://auth.test.:AUTH/token      | auth.test.:AUTH: a token realm at another host than tokenHost
            https://cdn.test:CDN/token         | cdn.test:CDN: a token realm at another host than tokenHost
            https://up.test:REGISTRY/token     | up.test:REGISTRY: a token realm at another host than tokenHost
            http://auth.test:AUTH/token        | auth.test:AUTH: not https
            https://u:p@auth.test:AUTH/token   | auth.test:AUTH: a login in the URL
            https://auth.test:AUTH/token#here  | auth.test:AUTH: a token realm with a query or a fragment
            https://auth.test:AUTH/token?a=b   | auth.test:AUTH: a token realm with a query or a fragment
            https://auth.test:AUTH/token?      | auth.test:AUTH: a token realm with a query or a fragment
            /token                             | a URL without a host
            https:token                        | a URL without a host
            https://auth.test:AUTH/to ken      | auth.test:AUTH: a token realm that is no URL
            ''                                 | a URL without a host
            """)
    void refusesRealmAndConnectsNowhere(final String realm, final String message) {
        this.withoutToken = this.challenge(this.withPorts(realm));

        this.assertFails(FetchDeniedException.class, this.withPorts(message));

        this.assertConnectedToTheRegistryAlone();
    }

    /** The challenge itself is short enough to be read: each slash of the service takes three characters in the URL. */
    @Test
    void refusesUrlAboveTheLimitAndConnectsNowhere() {
        this.withoutToken = this.challenge(this.realm() + "\",service=\"" + "/".repeat(3000));

        this.assertFails(FetchDeniedException.class, "a URL above 8 KiB");

        this.assertConnectedToTheRegistryAlone();
    }

    /** As for a redirect: the realm is not refused, it cannot be sent as it is. */
    @Test
    void failsAtRealmWithCharacterOutsideAscii() {
        this.withoutToken = this.challenge(this.withPorts("https://auth.test:AUTH/tök"));

        this.assertFails(IOException.class, this.tokenHost() + ": a URL with a character outside ASCII");

        this.assertConnectedToTheRegistryAlone();
    }

    private void assertConnectedToTheRegistryAlone() {
        assertEquals(1, this.registry.requests().size());
        assertEquals(1, this.registry.connections());
        assertEquals(0, this.tokens.connections());
        assertEquals(0, this.cdn.connections());
    }

    private String withPorts(final String text) {
        return text.replace("AUTH", Integer.toString(this.tokens.port()))
                .replace("CDN", Integer.toString(this.cdn.port()))
                .replace("REGISTRY", Integer.toString(this.registry.port()));
    }

    /** The mirror's client would fetch from an allowed host, so the realm is checked before. */
    @Test
    void refusesRealmAtAllowedHostAlsoWithTheTokenServiceAtTheRegistry() {
        this.withoutToken = this.challenge(this.cdn.url("cdn.test", "/token").toString());

        final var failure = assertThrows(FetchDeniedException.class, () -> this.read(this.sharing()));

        assertEquals("cdn.test:" + this.cdn.port() + ": a token realm at another host than tokenHost",
                failure.getMessage());
        assertEquals(1, this.registry.requests().size());
        assertEquals(0, this.cdn.connections());
    }

    @Test
    void followsNoRedirectOfTheTokenServiceElsewhere() {
        this.fromTokens = redirect(302, this.cdn.url("cdn.test", "/token").toString());

        this.assertFails(FetchDeniedException.class, "cdn.test:" + this.cdn.port() + ": a host that is not allowed");

        assertEquals(0, this.cdn.connections());
    }

    /** The mirror's client follows a redirect to an allowed host, without the login, but its answer is no token. */
    @Test
    void takesNoTokenFromAnAllowedHostThatTheRegistryRedirectsTo() {
        this.withoutToken = this.challenge(this.registry.url("up.test", "/token").toString());
        this.fromRegistryToken = redirect(302, this.cdn.url("cdn.test", "/token").toString());
        this.fromCdn = file(GOOD);

        final var failure = assertThrows(FetchDeniedException.class, () -> this.read(this.sharing()));

        assertEquals("up.test:" + this.registry.port() + ": a request for a token that led to another host",
                failure.getMessage());
        assertFalse(this.cdn.requests().getFirst().contains("Authorization"));
        assertEquals(2, this.registry.requests().size());
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"access_token\":\"a-token\"}", "{\"access_token\":\"b\",\"token\":\"a-token\"}",
            "{\"token\":\"b\",\"token\":\"a-token\"}", "{\"token\":null,\"access_token\":\"a-token\"}",
            "{\"x\":{\"token\":\"b\"},\"y\":[\"token\"],\"token\":\"a-token\",\"z\":{\"access_token\":\"b\"}}",
            "{\"token\":\"a-token\",\"expires_in\":300,\"issued_at\":\"2026-12-27T00:00:00Z\"}" })
    void takesTheToken(final String answer) throws IOException, GeneralSecurityException {
        this.fromTokens = file(answer);

        assertEquals("200 content", this.read(this.upstream()));
    }

    @Test
    void takesEveryCharacterOfToken() throws IOException, GeneralSecurityException {
        this.fromTokens = file("{\"token\":\"aZ09-._~+/==\"}");

        this.read(this.upstream());

        assertTrue(this.registry.requests().getLast().contains("Authorization: Bearer aZ09-._~+/==\r\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{}", "{\"token\":\"\",\"access_token\":\"a-token\"}", "{\"token\":1}",
            "{\"token\":123456789012345678901234567890}", "{\"token\":[\"a-token\"]}", "{\"token\":\"a b\"}",
            "{\"token\":\"a\\r\\nX: y\"}", "{\"token\":\"a=b\"}", "{\"token\":\"=\"}", "{\"Token\":\"a-token\"}",
            "{\"token\":\"a-token\",\"token\":null}" })
    void refusesAnswerWithoutUsableToken(final String answer) {
        this.fromTokens = file(answer);

        this.assertFails(IOException.class,
                this.tokenHost() + ": an answer to a request for a token without a usable one");

        assertEquals(1, this.registry.requests().size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '^',
            value = { "{\"token\":\"a-token\" | true", "{\"token\":\"a-token\",} | true", "not json | true",
                    "[\"a-token\"] | false", "{\"token\":\"a-token\"} {} | false" })
    void refusesAnswerThatCannotBeRead(final String answer, final boolean refusedByParser) {
        this.fromTokens = file(answer);

        final var failure = this.assertFails(IOException.class,
                this.tokenHost() + ": an answer to a request for a token that cannot be read");

        assertEquals(refusedByParser, failure.getCause() instanceof RefusedDocumentException, String.valueOf(failure));
        assertEquals(1, this.registry.requests().size());
    }

    @Test
    void readsAnswerOfNoMoreThan64KiB() throws IOException, GeneralSecurityException {
        final var largest = GOOD + " ".repeat((64 << 10) - GOOD.length());
        this.fromTokens = file(largest);
        assertEquals("200 content", this.read(this.upstream()));

        this.fromTokens = file(largest + " ");
        // Not the type of a refusal of content, which would let a stale copy stand in.
        this.assertFails(IOException.class,
                this.tokenHost() + ": an answer to a request for a token that cannot be read");
    }

    @ParameterizedTest
    @ValueSource(ints = { 503, 500, 429 })
    void saysThatTheTokenServiceIsUnavailable(final int status) {
        this.fromTokens = status(status);

        this.assertFails(UpstreamUnavailableException.class, this.tokenHost() + ": status " + status);

        assertEquals(1, this.registry.requests().size());
    }

    @Test
    void saysThatTheTokenServiceWasNotReached() throws IOException {
        this.tokens.close();

        this.assertFails(UpstreamUnavailableException.class, this.tokenHost() + ": HttpHostConnectException");
    }

    /** Never the content's 404, which would remove a stored copy. */
    @ParameterizedTest
    @ValueSource(ints = { 401, 403, 404, 410, 204 })
    void failsAtAnotherStatusOfTheTokenService(final int status) {
        this.fromTokens = status(status);

        this.assertFails(IOException.class, this.tokenHost() + ": status " + status + " to a request for a token");
    }

    @Test
    void refusesCompressedAnswer() {
        this.fromTokens = file(GOOD, "Content-Encoding: gzip");

        this.assertFails(IOException.class, this.tokenHost()
                + ": status 200 to a request for a token with a Content-Encoding, although none was asked for");
    }

    @Test
    void passesBrokenAnswerOn() throws IOException {
        this.tokens.close();
        try (var broken = TestUpstream.byHead((head, out) -> {
            TestUpstream.send(out, response(200, "{", "Content-Length: 40"));
            out.close();
        })) {
            final var upstream = this.upstream("auth.test:" + broken.port(), Optional.empty());
            this.withoutToken = this.challenge(broken.url("auth.test", "/token").toString());

            final var failure = assertThrows(BrokenBodyException.class, () -> this.read(upstream));

            assertTrue(String.valueOf(failure.getMessage()).startsWith("auth.test:" + broken.port() + ": "),
                    failure.toString());
        }
    }

    @Test
    void asksTheNextMirrorIfTheTokenServiceOfOneIsDown() throws IOException, GeneralSecurityException {
        try (var down = TestUpstream.answering(status(503));
                var mirrors = mirrors(this.upstream("auth.test:" + down.port(), Optional.empty()), this.upstream())) {
            final var realm = down.url("auth.test", "/token").toString();

            assertEquals("200 content", mirrors.ask(mirror -> {
                this.withoutToken = this.challenge(mirror.first() ? realm : this.realm());
                return READ.ask(mirror);
            }));

            assertEquals(1, down.requests().size());
            assertEquals(1, this.tokens.requests().size());
        }
    }

    @Test
    void sendsTheCachedTokenInPlaceOfTheLogin() throws IOException, GeneralSecurityException {
        try (var mirrors = mirrors(this.upstream())) {
            mirrors.ask(READ);

            assertEquals("200 content", mirrors.ask(READ));
        }

        assertEquals(3, this.registry.requests().size());
        final var request = this.registry.requests().getLast();
        assertTrue(request.contains(TOKEN), request);
        assertFalse(request.contains("Basic"), request);
        assertEquals(1, this.tokens.requests().size());
    }

    @ParameterizedTest
    @CsvSource({ "true, 200 content", "false, '401 '" })
    void renewsRefusedCachedTokenOnceAndKeepsTheSecondAnswer(final boolean takesTheNewOne, final String expected)
            throws IOException, GeneralSecurityException {
        try (var mirrors = mirrors(this.upstream())) {
            mirrors.ask(READ);
            this.accepted = "Authorization: Bearer b-token\r\n";
            this.fromTokens = file("{\"token\":\"" + (takesTheNewOne ? "b" : "c") + "-token\"}");

            assertEquals(expected, mirrors.ask(READ));
        }

        assertEquals(4, this.registry.requests().size());
        assertTrue(this.registry.requests().get(2).contains(TOKEN));
        assertTrue(this.registry.requests().getLast().contains((takesTheNewOne ? "b" : "c") + "-token"));
        assertEquals(2, this.tokens.requests().size());
    }

    /** Such an answer to a cached token is handed on, and the token stays. */
    @ParameterizedTest
    @ValueSource(ints = { 401, 403 })
    void keepsTheCachedTokenAtAnswerThatAsksForNone(final int status) throws IOException, GeneralSecurityException {
        try (var mirrors = mirrors(this.upstream())) {
            mirrors.ask(READ);
            this.withToken = status(status);
            assertEquals(status + " ", mirrors.ask(READ));
            this.withToken = file("content");

            assertEquals("200 content", mirrors.ask(READ));
        }

        assertEquals(4, this.registry.requests().size());
        assertTrue(this.registry.requests().stream().skip(1).allMatch(head -> head.contains(TOKEN)));
        assertEquals(1, this.tokens.requests().size());
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Two reads at once, the token service held until one of them waits for the token that the other one fetches. Both
     * were refused by then.
     */
    private List<String> readTwice(final Mirrors mirrors) throws InterruptedException, ExecutionException {
        final var release = new CountDownLatch(1);
        this.beforeToken = () -> await(release);
        final var reads = Stream.generate(() -> new FutureTask<>(() -> {
            try {
                return mirrors.ask(READ);
            } catch (final IOException e) {
                return e.getClass().getSimpleName() + " " + e.getMessage();
            }
        })).limit(2).toList();
        final var threads = reads.stream().map(Thread.ofVirtual()::start).toList();
        UpstreamChecks.await(() -> threads.stream().flatMap(thread -> Stream.of(thread.getStackTrace()))
                .anyMatch(UpstreamChecks::waitsForFetch));
        release.countDown();
        return List.of(reads.getFirst().get(), reads.getLast().get());
    }

    @Test
    void sharesOneTokenBetweenTwoReads() throws Exception {
        try (var mirrors = mirrors(this.upstream())) {
            assertEquals(List.of("200 content", "200 content"), this.readTwice(mirrors));
        }

        assertEquals(4, this.registry.requests().size());
        assertEquals(1, this.tokens.requests().size());
    }

    /** Both send the cached token, since the registry answers neither before it has both requests. */
    @Test
    void sharesOneNewTokenBetweenTwoReadsWhoseCachedOneIsRefused() throws Exception {
        try (var mirrors = mirrors(this.upstream())) {
            mirrors.ask(READ);
            this.accepted = "Authorization: Bearer b-token\r\n";
            this.fromTokens = file("{\"token\":\"b-token\"}");
            final var both = new CountDownLatch(2);
            this.beforeRefusal = () -> {
                both.countDown();
                await(both);
            };

            assertEquals(List.of("200 content", "200 content"), this.readTwice(mirrors));
        }

        assertEquals(6, this.registry.requests().size());
        assertEquals(2, this.registry.requests().stream().skip(2).filter(head -> head.contains(TOKEN)).count());
        assertEquals(2, this.tokens.requests().size());
    }

    @Test
    void sharesTheFailureBetweenTwoReadsAndTriesAnew() throws Exception {
        this.fromTokens = status(503);
        final var failure = "UpstreamUnavailableException " + this.tokenHost() + ": status 503";
        try (var mirrors = mirrors(this.upstream())) {
            assertEquals(List.of(failure, failure), this.readTwice(mirrors));
            assertEquals(1, this.tokens.requests().size());
            this.fromTokens = file(GOOD);

            assertEquals("200 content", mirrors.ask(READ));
        }

        assertEquals(2, this.tokens.requests().size());
    }

    /** What the answer says, within a minute and an hour, and a minute if it says nothing usable. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ''                                     | 60
            ,"expires_in":59                       | 60
            ,"expires_in":60                       | 60
            ,"expires_in":61                       | 61
            ,"expires_in":300                      | 300
            ,"expires_in":3600                     | 3600
            ,"expires_in":3601                     | 3600
            ,"expires_in":2147483647               | 3600
            ,"expires_in":2147483648               | 60
            ,"expires_in":123456789012345678901234 | 60
            ,"expires_in":-300                     | 60
            ,"expires_in":300.0                    | 60
            ,"expires_in":3e2                      | 60
            ,"expires_in":"300"                    | 60
            ,"expires_in":null                     | 60
            ,"expires_in":true                     | 60
            ,"expires_in":[300]                    | 60
            ,"x":{"expires_in":300}                | 60
            ,"expires_in":300,"expires_in":600     | 600
            ,"expires_in":600,"expires_in":"600"   | 60
            """)
    void readsHowLongTheTokenLasts(final String more, final long seconds) throws IOException, GeneralSecurityException {
        this.fromTokens = file("{\"token\":\"a-token\"" + more + "}");
        final var alone = TestUpstream.upstream(this.tokens.url("auth.test", "/"));
        try (var client = TestUpstream.clientOf(alone)) {
            final var token =
                    new TokenService(client, alone).fetch(new Challenge(this.realm(), Optional.empty()), "scope");

            assertEquals(Duration.ofSeconds(seconds), token.lifetime());
            assertFalse(token.toString().contains("a-token"), token.toString());
        }
    }

    @Test
    void interruptWhileReadingTheTokenEndsTheRequest() throws IOException, GeneralSecurityException {
        // The start of an answer and no more.
        this.fromTokens = response(200, "{", "Content-Length: 40");
        try (var mirrors = mirrors(this.upstream())) {
            final var read = new InterruptedRead(() -> mirrors.ask(READ));

            read.awaitFrame(frame -> "readAllBytes".equals(frame.getMethodName()));
            read.interrupt();

            assertTimeoutPreemptively(Duration.ofSeconds(5), this.tokens::awaitClosed);
            assertEquals(1, this.registry.requests().size());
        }
    }
}
