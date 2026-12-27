package de.vptr.nucleus.core.upstream;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.hc.core5.http.HttpStatus;

import de.vptr.nucleus.core.config.Upstream;

/** The mirrors of one repository, asked in order (ADR-16). Safe for concurrent use. */
public final class Mirrors implements Closeable {

    /** What to ask a mirror for. It may take several requests, which then all go to the same mirror. */
    @FunctionalInterface
    public interface Question<T> {

        /**
         * Asks this mirror. It closes what it opened before it throws.
         *
         * @throws UpstreamUnavailableException
         *             if the next mirror may be asked
         * @throws IOException
         *             if the search ends here
         */
        T ask(Mirror mirror) throws IOException;
    }

    /**
     * Makes the client of one mirror or of its token service. Tests pass their own resolver and time limits this way.
     */
    @FunctionalInterface
    interface Clients {
        UpstreamClient of(Upstream upstream) throws GeneralSecurityException, IOException;
    }

    /** One of the mirrors. */
    public static final class Mirror {

        /**
         * In a decoded path: a character outside printable ASCII or a space, one of {@code %?#}, a backslash or a dot
         * segment.
         */
        private static final Pattern ODD_PATH = Pattern.compile("[^!-~]|[%?#\\\\]|/\\.\\.?([;/]|$)");

        private final URI url;
        /** The path of the URL and the upstream's {@code credentialPaths}. */
        private final List<String> loginPaths;
        private final UpstreamClient client;
        private final TokenCache tokens;
        private final boolean first;
        private final InstantSource clock;
        /** Written by the threads that ask, and read by any other. */
        private volatile Optional<Instant> answeredAt = Optional.empty();
        private volatile Optional<MirrorHealth.Failure> lastFailure = Optional.empty();

        /** One request to the mirror, or several that end in one answer. */
        @FunctionalInterface
        private interface Request {
            UpstreamAnswer send() throws IOException;
        }

        private Mirror(final Upstream upstream, final UpstreamClient client, final TokenCache tokens,
                final boolean first, final InstantSource clock) {
            this.url = upstream.url();
            this.loginPaths =
                    Stream.concat(Stream.of(this.url.getRawPath()), upstream.credentialPaths().stream()).toList();
            this.client = client;
            this.tokens = tokens;
            this.first = first;
            this.clock = clock;
        }

        /**
         * As {@link UpstreamClient#get}, for a path below this mirror's URL.
         *
         * @param path
         *            a path relative to the mirror's URL, without a leading slash. It is sent as it is, so the caller
         *            has escaped what needs it
         */
        public UpstreamAnswer get(final String path, final String accept, final long maxBytes) throws IOException {
            // Not URI.resolve, which reads "a:b/c" as a URL with the scheme "a". The mirror's URL ends in a slash.
            return this.recorded(() -> this.client.get(URI.create(this.url + path), accept, maxBytes));
        }

        /**
         * As {@link UpstreamClient#get}, for a link that a document of this mirror names. The client's rules decide
         * whether the URL may be fetched: it has to be https, at the upstream's own host or one of its
         * {@code allowedHosts}.
         * <p>
         * The login goes with the request only if {@code byOrigin} holds, the link's path as written begins with the
         * path of the mirror's URL or with one of the upstream's {@code credentialPaths}, and the path is plain once
         * decoded. Else the link is fetched without it. Plain means printable ASCII without a space, any of
         * {@code %?#}, a backslash or a dot segment, where a {@code ;} ends a segment too. The path is decoded once for
         * that, since a registry may write a scope as {@code %40scope%2Fname}. Its start is compared as written, since
         * a server may read {@code %2F} as part of a name.
         *
         * @param byOrigin
         *            whether the mirror's own host sent the document that names the link, see
         *            {@link UpstreamAnswer#fromOrigin}; without it the login never goes with the request
         * @throws FetchDeniedException
         *             for a URL that they refuse
         */
        public UpstreamAnswer get(final URI url, final String accept, final long maxBytes, final boolean byOrigin)
                throws IOException {
            return this.recorded(() -> byOrigin && this.isBelowLoginPath(url) ? this.client.get(url, accept, maxBytes)
                    : this.client.getWithoutLogin(url, accept, maxBytes));
        }

        /** Sends the request and keeps what it says of the mirror's health. */
        private UpstreamAnswer recorded(final Request request) throws IOException {
            try {
                final var answer = request.send();
                this.answeredAt = Optional.of(this.clock.instant());
                return answer;
            } catch (final IOException e) {
                // A link from a document can name a host of any length.
                this.lastFailure = Optional.of(new MirrorHealth.Failure(this.clock.instant(),
                        "%.500s".formatted(Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()))));
                throw e;
            }
        }

        private MirrorHealth health() {
            return new MirrorHealth(this.host(), this.answeredAt, this.lastFailure);
        }

        /**
         * As {@link #get(String, String, long)}, for a registry that may ask for a Bearer token. A token that is cached
         * for this scope goes with the request in place of the login. If the mirror's own host answers 401 with a
         * Bearer challenge, another token for this scope is taken, from the cache or from the upstream's
         * {@code tokenHost}, and the request is sent once more with it. The answer of that second request is returned,
         * whatever it is. The scope that the challenge names is never used. For {@link #health} all this is one
         * request.
         *
         * @param scope
         *            the least that the request needs, such as {@code repository:library/alpine:pull}
         * @throws FetchDeniedException
         *             also for a challenge that names a realm that is refused
         */
        public UpstreamAnswer getForScope(final String scope, final String path, final String accept,
                final long maxBytes) throws IOException {
            return this.recorded(() -> this.askForScope(scope, URI.create(this.url + path), accept, maxBytes));
        }

        private UpstreamAnswer askForScope(final String scope, final URI url, final String accept, final long maxBytes)
                throws IOException {
            final var cached = this.tokens.cached(scope);
            final var answer = cached.isPresent() ? this.client.getWithToken(url, accept, maxBytes, cached.get())
                    : this.client.get(url, accept, maxBytes);
            if (answer.status() != HttpStatus.SC_UNAUTHORIZED || !answer.fromOrigin()) {
                return answer;
            }
            final var challenge = Challenge.of(answer.headers().getOrDefault("www-authenticate", ""), this.host());
            if (challenge.isEmpty()) {
                return answer;
            }
            answer.close();
            final var token = this.tokens.get(scope, challenge.get(), cached);
            return this.client.getWithToken(url, accept, maxBytes, token);
        }

        /** Never for a URL without a path, such as an opaque one. */
        private boolean isBelowLoginPath(final URI link) {
            final var written = link.getRawPath();
            return written != null && this.loginPaths.stream().anyMatch(written::startsWith)
                    && !ODD_PATH.matcher(link.getPath()).find();
        }

        /** The host of the mirror's URL, with the port if the URL names one. For messages. */
        public String host() {
            return this.url.getRawAuthority();
        }

        /** Whether it is asked before all others. A 404 of a later one does not say that content was removed. */
        public boolean first() {
            return this.first;
        }
    }

    private final String identity;
    private final List<Mirror> inOrder = new ArrayList<>();
    /** Every client of the mirrors and of their token services. */
    private final List<UpstreamClient> opened = new ArrayList<>();

    /**
     * Takes about 0.1 s, for the identity.
     *
     * @param upstreams
     *            at least one, in the order they are asked
     * @param bodyTime
     *            as for {@link UpstreamClient}: a body for which little is allowed gets less
     */
    public Mirrors(final List<Upstream> upstreams, final RefusalListener listener, final Duration bodyTime)
            throws GeneralSecurityException, IOException {
        this(upstreams, upstream -> new UpstreamClient(upstream, listener, bodyTime), InstantSource.system());
    }

    Mirrors(final List<Upstream> upstreams, final Clients clients, final InstantSource clock)
            throws GeneralSecurityException, IOException {
        this.identity = UpstreamIdentity.of(upstreams.getFirst());
        try {
            for (final var upstream : upstreams) {
                final var client = this.open(clients, upstream);
                // The token service as an upstream of its own: the same login and rules, and no other host.
                final var alone = new Upstream(URI.create("https://" + upstream.tokenHost() + "/"),
                        upstream.credentials(), Set.of(), Set.of(), upstream.privateAddresses(), upstream.authorities(),
                        upstream.tokenHost());
                final var shared = TargetRules.hostAndPort(alone.url()).equals(TargetRules.hostAndPort(upstream.url()));
                final var service = new TokenService(shared ? client : this.open(clients, alone), alone);
                final var tokens = new TokenCache(service::fetch, System::nanoTime);
                this.inOrder.add(new Mirror(upstream, client, tokens, this.inOrder.isEmpty(), clock));
            }
        } catch (final GeneralSecurityException | IOException | RuntimeException | Error e) {
            this.close();
            throw e;
        }
    }

    private UpstreamClient open(final Clients clients, final Upstream upstream)
            throws GeneralSecurityException, IOException {
        final var client = clients.of(upstream);
        this.opened.add(client);
        return client;
    }

    /**
     * Puts the question to the mirrors in order until one does not fail with an {@link UpstreamUnavailableException}.
     * Whatever else it returns or throws ends the search.
     *
     * @throws UpstreamUnavailableException
     *             if every mirror was unavailable. It names all their failures
     */
    public <T> T ask(final Question<T> question) throws IOException {
        final var failures = new ArrayList<String>();
        for (final var mirror : this.inOrder) {
            try {
                return question.ask(mirror);
            } catch (final UpstreamUnavailableException e) {
                failures.add(e.getMessage());
            }
        }
        throw new UpstreamUnavailableException(String.join("; ", failures));
    }

    /**
     * What content from these mirrors is cached under, for {@code ResourceKey.upstream()}. It is made from the first
     * mirror alone and changes with its URL or login (ADR-17), so a fallback can be added while the first is down
     * without losing what is cached. It names the first mirror's host and holds no credential in readable form.
     */
    public String identity() {
        return this.identity;
    }

    /** The health of each mirror, in the order they are asked. */
    public List<MirrorHealth> health() {
        return this.inOrder.stream().map(Mirror::health).toList();
    }

    /** Closes every client, with the answers that are still open. */
    @Override
    public void close() throws IOException {
        closeAll(this.opened.iterator());
    }

    /** Closes each of them, also after one has thrown. */
    public static void closeAll(final Iterator<? extends Closeable> rest) throws IOException {
        if (rest.hasNext()) {
            try (Closeable _ = rest.next()) {
                closeAll(rest);
            }
        }
    }
}
