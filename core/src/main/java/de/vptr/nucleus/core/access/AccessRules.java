package de.vptr.nucleus.core.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.InstantSource;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.config.AccessToken;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.digest.Digest;

/**
 * Decides whether a request may read a repository, or pass the {@code /v2/} of a registry. A token is sent as the
 * password of HTTP Basic; the user name is ignored.
 */
public final class AccessRules {

    private static final int UNAUTHORIZED = 401;
    private static final int FORBIDDEN = 403;
    /** Gives no space back, so that a hostile value is read once and not once for each of its spaces. */
    private static final Pattern BASIC = Pattern.compile("basic ++(.*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TOKEN = Pattern.compile("nucleus_[0-9a-f]{64}");
    /** Not logged: by default, Maven asks without a login first. */
    private static final Refusal NO_LOGIN = new Refusal(UNAUTHORIZED, Optional.empty());
    private static final Refusal MALFORMED = refusal(UNAUTHORIZED, "the Authorization header is not one Basic login");
    private static final Refusal UNKNOWN = refusal(UNAUTHORIZED, "unknown password");

    private final List<AccessToken> tokens;
    private final InstantSource clock;

    /** Knows these tokens. The clock says whether one has expired. */
    public AccessRules(final List<AccessToken> tokens, final InstantSource clock) {
        this.tokens = List.copyOf(tokens);
        this.clock = clock;
    }

    /**
     * Checks one request. An anonymous repository does not look at {@code authorization}, since a proxy's own login may
     * be in it.
     *
     * @param authorization
     *            the values of the request's {@code Authorization} fields
     * @param address
     *            the client's network address, whom to charge for a download from an anonymous repository
     */
    public Access check(final Repository repository, final List<String> authorization, final String address) {
        return repository.isAnonymous() ? new Grant(repository.name(), address, false)
                : this.checkLogin(repository, authorization);
    }

    /** As {@link #check}, for a repository that is not anonymous. */
    private Access checkLogin(final Repository repository, final List<String> authorization) {
        if (authorization.isEmpty()) {
            return NO_LOGIN;
        }
        final var password = authorization.size() == 1 ? password(authorization.getFirst()) : Optional.<String>empty();
        return password.<Access>map(value -> this.judge(repository, value)).orElse(MALFORMED);
    }

    /**
     * Checks a request for the {@code /v2/} of a host with these repositories. It names no repository, and a container
     * client is understood to decide by its answer whether to send a login. So it asks for one if any of them needs a
     * token, and a token that opens one of those is enough. It gives no {@link Grant}: nothing is read with it.
     *
     * @return the refusal, empty if the request is let through
     */
    public Optional<Refusal> checkHost(final List<Repository> repositories, final List<String> authorization) {
        final var answers = repositories.stream().filter(repository -> !repository.isAnonymous())
                .map(repository -> this.checkLogin(repository, authorization)).toList();
        return answers.stream().anyMatch(Grant.class::isInstance) ? Optional.empty()
                : answers.stream().map(Refusal.class::cast).findFirst();
    }

    private Access judge(final Repository repository, final String password) {
        // Without this, a password that somebody chose would work if its hash is in the file, and this fast hash does
        // not protect it.
        if (!TOKEN.matcher(password).matches()) {
            return UNKNOWN;
        }
        final var sha256 = Digest.sha256Of(password.getBytes(StandardCharsets.ISO_8859_1));
        return this.tokens.stream().filter(token -> isSame(sha256, token.sha256())).findFirst()
                .<Access>map(token -> this.admit(repository, token)).orElse(UNKNOWN);
    }

    private Access admit(final Repository repository, final AccessToken token) {
        if (LocalDate.ofInstant(this.clock.instant(), ZoneOffset.UTC).isAfter(token.expires())) {
            return refusal(UNAUTHORIZED, "token " + token.name() + " has expired");
        }
        // An address never holds a space, so a token's client cannot be mistaken for one.
        return repository.access().contains(token.name()) ? new Grant(repository.name(), "token " + token.name(), true)
                : refusal(FORBIDDEN, "token " + token.name() + " is not listed in access");
    }

    /** The password of one Basic login, empty if the value is none. Any bytes are accepted: the pattern decides. */
    private static Optional<String> password(final String authorization) {
        final var basic = BASIC.matcher(authorization);
        if (!basic.matches()) {
            return Optional.empty();
        }
        final String login;
        try {
            login = new String(Base64.getDecoder().decode(basic.group(1)), StandardCharsets.ISO_8859_1);
        } catch (final IllegalArgumentException _) {
            return Optional.empty();
        }
        final var colon = login.indexOf(':');
        return colon < 0 ? Optional.empty() : Optional.of(login.substring(colon + 1));
    }

    /** Compares two hashes in a time that does not tell how much of them is alike. */
    static boolean isSame(final Digest one, final Digest other) {
        return MessageDigest.isEqual(bytes(one), bytes(other));
    }

    private static byte[] bytes(final Digest digest) {
        return digest.hex().getBytes(StandardCharsets.US_ASCII);
    }

    private static Refusal refusal(final int status, final String reason) {
        return new Refusal(status, Optional.of(reason));
    }
}
