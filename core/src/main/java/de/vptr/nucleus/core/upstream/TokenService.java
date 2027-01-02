package de.vptr.nucleus.core.upstream;

import static de.vptr.nucleus.core.parse.JsonObjects.nextName;
import static de.vptr.nucleus.core.parse.JsonObjects.string;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Pattern;

import org.apache.hc.core5.http.HttpStatus;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.JsonObjects;

/**
 * Asks the token service of one upstream for tokens, at the upstream's {@code tokenHost}, and takes none from any other
 * host. Safe for concurrent use.
 */
final class TokenService {

    /**
     * A token and how long it may be used, which is what the answer says in {@code expires_in}, at least a minute and
     * at most an hour.
     */
    record Token(Secret secret, Duration lifetime) {
    }

    private static final int MAX_ANSWER = 64 << 10;
    /** The {@code b64token} of RFC 6750, which a header can hold as it is. */
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~+/-]++=*+");

    private final UpstreamClient client;
    /** Those of an upstream that is the token service alone: https, no login in a URL, its host and no other. */
    private final TargetRules rules;
    /** The {@code host:port} of the token service, for messages. */
    private final String host;

    /**
     * Sends nothing yet.
     *
     * @param client
     *            sends the requests, with its upstream's login
     * @param alone
     *            the token service as an upstream without allowed hosts
     */
    TokenService(final UpstreamClient client, final Upstream alone) {
        this.client = client;
        this.rules = new TargetRules(alone);
        this.host = TargetRules.hostAndPort(alone.url());
    }

    /**
     * A token for this scope from the realm that the challenge names.
     *
     * @throws FetchDeniedException
     *             for a realm that is not an https URL at the token service's host, or has a login, a query or a
     *             fragment, or whose URL is above 8 KiB with the service and the scope, which gets no request, and for
     *             an answer that came after a redirect to another host
     * @throws UpstreamUnavailableException
     *             if the token service was not reached or answered 5xx or 429
     * @throws BrokenBodyException
     *             if its answer broke off
     * @throws IOException
     *             for a realm with a character outside ASCII, at any other status but 200, and for an answer that
     *             cannot be read, being too large included, or has no usable token
     */
    Token fetch(final Challenge challenge, final String scope) throws IOException {
        final var url = this.url(challenge, scope);
        final byte[] document;
        try (var answer = this.client.get(url, "application/json", MAX_ANSWER)) {
            // The client of a mirror also follows a redirect to the mirror's allowed hosts.
            if (!answer.fromOrigin()) {
                throw new FetchDeniedException(this.host + ": a request for a token that led to another host");
            }
            final var status = this.host + ": status " + answer.status() + " to a request for a token";
            if (answer.status() != HttpStatus.SC_OK) {
                throw new IOException(status);
            }
            if (answer.compressed()) {
                throw new IOException(status + " with a Content-Encoding, although none was asked for");
            }
            document = answer.body().readAllBytes();
        } catch (final RefusedContentException e) {
            // Its type would let a stale copy of the content stand in, which no answer of a token service may.
            throw this.unreadable(e);
        }
        return this.token(document);
    }

    /**
     * The realm with the service and the scope as its query. A message names the realm's host and port at most.
     */
    @SuppressWarnings("PMD.PreserveStackTrace") // its text quotes the realm
    private URI url(final Challenge challenge, final String scope) throws IOException {
        final URI realm;
        try {
            realm = new URI(challenge.realm());
        } catch (final URISyntaxException e) {
            throw new FetchDeniedException(this.host + ": a token realm that is no URL");
        }
        // Before the rules, whose "not allowed" would point an operator to allowedHosts, which does not help here.
        // Without a host the rules refuse it.
        if (realm.getHost() != null && !this.rules.isOrigin(TargetRules.hostAndPort(realm))) {
            throw new FetchDeniedException(
                    TargetRules.hostAndPort(realm) + ": a token realm at another host than tokenHost");
        }
        this.rules.check(realm);
        // Its query could name a scope of the registry's choice beside ours.
        if (realm.getRawQuery() != null || realm.getRawFragment() != null) {
            throw new FetchDeniedException(this.host + ": a token realm with a query or a fragment");
        }
        return URI
                .create(realm + "?" + challenge.service().map(service -> "service=" + encoded(service) + "&").orElse("")
                        + "scope=" + encoded(scope));
    }

    private static String encoded(final String value) {
        // It writes a space as "+", which means one in a form but not in every query, and a "+" as "%2B".
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The number at the parser's token if it is a whole one that fits an {@code int}, else 0. */
    private static int seconds(final JsonParser parser) throws IOException {
        // Looked at first: asking a large number for an int would refuse the document.
        return parser.currentToken() == JsonToken.VALUE_NUMBER_INT
                && parser.getNumberType() == JsonParser.NumberType.INT ? parser.getIntValue() : 0;
    }

    private IOException unreadable(final IOException cause) {
        return new IOException(this.host + ": an answer to a request for a token that cannot be read", cause);
    }

    private Token token(final byte[] document) throws IOException {
        final Optional<Token> found;
        try {
            found = JsonObjects.read(new ByteArrayInputStream(document), TokenService::usable);
        } catch (final IOException e) {
            throw this.unreadable(e);
        }
        return found.orElseThrow(
                () -> new IOException(this.host + ": an answer to a request for a token without a usable one"));
    }

    /**
     * The {@code token} of the answer's object, else its {@code access_token}, with the lifetime from
     * {@code expires_in}, a minute if that is no whole number that fits an {@code int}. Of two equal names the last
     * counts.
     */
    private static Optional<Token> usable(final JsonParser parser) throws IOException {
        var token = Optional.<String>empty();
        var accessToken = Optional.<String>empty();
        var seconds = 0;
        for (var name = nextName(parser); name != null; name = nextName(parser)) {
            if ("token".equals(name)) {
                token = string(parser);
            } else if ("access_token".equals(name)) {
                accessToken = string(parser);
            } else if ("expires_in".equals(name)) {
                seconds = seconds(parser);
            }
            parser.skipChildren();
        }
        final var lifetime = Duration.ofSeconds(Math.clamp(seconds, 60, 3600));
        return (token.isPresent() ? token : accessToken).filter(TOKEN.asMatchPredicate())
                .map(value -> new Token(new Secret(value), lifetime));
    }
}
