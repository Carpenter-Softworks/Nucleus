package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import org.apache.hc.client5.http.auth.AuthChallenge;
import org.apache.hc.client5.http.auth.ChallengeType;
import org.apache.hc.client5.http.impl.auth.AuthChallengeParser;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.message.ParserCursor;

/** What a Bearer challenge says about where to get a token. Both values are as the server sent them. */
record Challenge(String realm, Optional<String> service) {

    /** The cache keeps what a challenge names, and the parser makes an object of each parameter. */
    private static final int MAX_FIELD = 4096;

    // Without UNICODE_CASE only ASCII letters match their other case.
    private static final Pattern BEARER = Pattern.compile("bearer", Pattern.CASE_INSENSITIVE);
    private static final Pattern REALM = Pattern.compile("realm", Pattern.CASE_INSENSITIVE);
    private static final Pattern SERVICE = Pattern.compile("service", Pattern.CASE_INSENSITIVE);

    /** Neither value, which no log may hold. */
    @Override
    public String toString() {
        return "Challenge";
    }

    /**
     * The first Bearer challenge of a {@code WWW-Authenticate} field, empty if it has none. Unknown parameters are
     * ignored.
     *
     * @param field
     *            all values of the field, joined by commas
     * @param host
     *            of the server that sent it, for the message
     * @throws IOException
     *             for a field longer than 4096 characters, for a field that names Bearer and cannot be read, and for a
     *             Bearer challenge without exactly one {@code realm}
     */
    @SuppressWarnings("PMD.PreserveStackTrace") // the library's text is about what the server sent
    static Optional<Challenge> of(final String field, final String host) throws IOException {
        if (field.length() > MAX_FIELD) {
            throw new IOException(host + ": a WWW-Authenticate field larger than allowed");
        }
        final var unreadable = host + ": a Bearer challenge that cannot be read";
        final List<AuthChallenge> challenges;
        try {
            challenges = AuthChallengeParser.INSTANCE.parse(ChallengeType.TARGET, field,
                    new ParserCursor(0, field.length()));
        } catch (final ParseException e) {
            if (BEARER.matcher(field).find()) {
                throw new IOException(unreadable);
            }
            return Optional.empty();
        }
        final var bearer = challenges.stream().filter(challenge -> BEARER.matcher(challenge.getSchemeName()).matches())
                .findFirst();
        if (bearer.isEmpty()) {
            return Optional.empty();
        }
        // None for a challenge without parameters.
        final var parameters = Objects.requireNonNullElse(bearer.get().getParams(), List.<NameValuePair>of());
        final var realms = values(parameters, REALM);
        if (realms.size() != 1) {
            throw new IOException(unreadable);
        }
        return Optional.of(new Challenge(realms.getFirst(), values(parameters, SERVICE).stream().findFirst()));
    }

    /** The values of the parameters of this name, whatever its case. */
    private static List<String> values(final List<NameValuePair> parameters, final Pattern name) {
        return parameters.stream().filter(parameter -> name.matcher(parameter.getName()).matches())
                .map(NameValuePair::getValue).filter(Objects::nonNull).toList();
    }
}
