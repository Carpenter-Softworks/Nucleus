package de.vptr.nucleus.core.upstream;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.apache.hc.client5.http.ClientProtocolException;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.MessageConstraintException;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.RefusedContentException;

/** Fetches from one upstream and its allowed hosts. Safe for concurrent use. */
public final class UpstreamClient implements Closeable {

    /** A body for which no more bytes than this are allowed gets 60 s, whatever the client's {@code bodyTime}. */
    public static final int SMALL_BODY = 1 << 20;

    private static final int MAX_REASONS = 10;
    private static final int MAX_REDIRECTS = 5;
    private static final TimeValue MAX_IDLE = TimeValue.ofMinutes(1);
    /** How much of a body that nobody needs is read, to keep the connection. */
    private static final int MAX_UNNEEDED = 8 * 1024;
    /** What a connection attempt finds in the context of its request. */
    private static final String REQUEST = "nucleus.request";
    private static final String HOST = "nucleus.host";

    private final PoolingHttpClientConnectionManagerBuilder pools;
    private PoolingHttpClientConnectionManager connections;
    private CloseableHttpClient client;
    private boolean closed;
    private final TargetRules targets;
    private final Optional<Credentials> credentials;
    private final RefusalListener listener;
    private final Timeouts timeouts;

    /**
     * Trusts the upstream's own certificate authorities if it names any, else the JVM's.
     *
     * @param bodyTime
     *            the longest a body may take, however steadily it arrives: the {@code fillDuration} of the fills. A
     *            body for which at most {@link #SMALL_BODY} bytes are allowed gets 60 s instead
     */
    public UpstreamClient(final Upstream upstream, final RefusalListener listener, final Duration bodyTime)
            throws GeneralSecurityException, IOException {
        this(upstream, listener, InetAddress::getAllByName, Timeouts.withBody(bodyTime));
    }

    UpstreamClient(final Upstream upstream, final RefusalListener listener, final Lookup lookup,
            final Timeouts timeouts) throws GeneralSecurityException, IOException {
        this.targets = new TargetRules(upstream);
        this.credentials = upstream.credentials();
        this.listener = listener;
        this.timeouts = timeouts;
        final var tls = new DefaultClientTlsStrategy(tlsContext(upstream.authorities()),
                HostnameVerificationPolicy.BUILTIN, null);
        this.pools = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new AddressGuard(lookup, upstream.privateAddresses()))
                .setTlsSocketStrategy(reporting(tls, listener))
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.of(timeouts.connect()))
                        .setSocketTimeout(Timeout.of(timeouts.read()))
                        // Before every reuse: the server may have closed the connection.
                        .setValidateAfterInactivity(TimeValue.ZERO_MILLISECONDS).build())
                // The limits on fills bound the connections (ADR-19), for all mirrors together.
                .setMaxConnPerRoute(Integer.MAX_VALUE).setMaxConnTotal(Integer.MAX_VALUE);
        this.connections = this.pools.build();
        this.client = clientOn(this.connections);
    }

    private static CloseableHttpClient clientOn(final PoolingHttpClientConnectionManager connections) {
        return HttpClients.custom().setConnectionManager(connections).setUserAgent("nucleus")
                .setDefaultRequestConfig(
                        RequestConfig.custom().setAuthenticationEnabled(false).setProtocolUpgradeEnabled(false).build())
                .disableRedirectHandling().disableAutomaticRetries().disableContentCompression()
                .disableCookieManagement().evictIdleConnections(MAX_IDLE).build();
    }

    /** The library's client, a new one if the library closed the connections, as it does after an {@code Error}. */
    private synchronized CloseableHttpClient client() {
        if (this.connections.isClosed() && !this.closed) {
            // Its thread for idle connections still runs.
            this.client.close(CloseMode.IMMEDIATE);
            final var next = this.pools.build();
            this.client = clientOn(next);
            // Last, so that the next request tries again if this one runs out of memory too.
            this.connections = next;
        }
        return this.client;
    }

    /** For tests, which close them as the library would. */
    synchronized PoolingHttpClientConnectionManager connections() {
        return this.connections;
    }

    private static SSLContext tlsContext(final List<X509Certificate> authorities)
            throws GeneralSecurityException, IOException {
        KeyStore trusted = null;
        if (!authorities.isEmpty()) {
            trusted = KeyStore.getInstance(KeyStore.getDefaultType());
            trusted.load(null, null);
            for (var i = 0; i < authorities.size(); i++) {
                trusted.setCertificateEntry("authority" + i, authorities.get(i));
            }
        }
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        // Without a key store these are the JVM's public authorities.
        trust.init(trusted);
        final var context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        return context;
    }

    /** Reports each connection that fails over its certificate: the next address, which is tried then, may work. */
    private static TlsSocketStrategy reporting(final TlsSocketStrategy tls, final RefusalListener listener) {
        return (socket, target, port, attachment, context) -> {
            // Unchecked, because the client would answer an IOException by connecting to the next address.
            if (((HttpGet) context.getAttribute(REQUEST)).isCancelled()) {
                throw new IllegalStateException("cancelled");
            }
            try {
                return tls.upgrade(socket, target, port, attachment, context);
            } catch (final IOException e) {
                if (Stream.iterate((Throwable) e, Objects::nonNull, Throwable::getCause).limit(MAX_REASONS)
                        .anyMatch(CertificateException.class::isInstance)) {
                    listener.refused((String) context.getAttribute(HOST), e);
                }
                throw e;
            }
        };
    }

    /**
     * Returns the final answer, whatever its status, except 5xx and 429. The caller closes it.
     * <p>
     * Only https URLs of at most 8 KiB are fetched, of the upstream's own {@code host:port} and of its allowed hosts,
     * and redirects are followed under the same rule, at most five of them. The upstream's login goes to the
     * {@code host:port} of its URL only, and no longer once a redirect has led elsewhere.
     * <p>
     * The path is sent as it is, with its percent-encoding and any dot segment. Headers and body come as the server
     * sent them, which can be a compressed body although none was asked for.
     *
     * @param url
     *            in ASCII
     * @param accept
     *            the {@code Accept} header
     * @param maxBytes
     *            the most the body may hold
     * @throws UpstreamUnavailableException
     *             if the next mirror may be asked (ADR-16). How the body fails later is with {@link UpstreamAnswer}
     * @throws FetchDeniedException
     *             if nucleus refused the URL or a redirect, which is a security event. It is logged only if the caller
     *             lets it reach the fill
     * @throws IOException
     *             if the answer cannot be used
     */
    public UpstreamAnswer get(final URI url, final String accept, final long maxBytes) throws IOException {
        return this.fetch(url, accept, maxBytes, this.credentials.map(UpstreamClient::basic));
    }

    /** As {@link #get}, but the login stays out, also after a redirect. */
    public UpstreamAnswer getWithoutLogin(final URI url, final String accept, final long maxBytes) throws IOException {
        return this.fetch(url, accept, maxBytes, Optional.empty());
    }

    /** As {@link #get}, with this Bearer token wherever the login would go, and without the login. */
    UpstreamAnswer getWithToken(final URI url, final String accept, final long maxBytes, final Secret token)
            throws IOException {
        return this.fetch(url, accept, maxBytes, Optional.of("Bearer " + token.reveal()));
    }

    private UpstreamAnswer fetch(final URI url, final String accept, final long maxBytes,
            final Optional<String> authorization) throws IOException {
        final var start = System.nanoTime();
        var target = url;
        var atOrigin = true;
        for (var redirects = 0;; redirects++) {
            final var host = this.targets.check(target);
            // Never true again after one request elsewhere, which could choose what the login or token is sent for.
            atOrigin &= this.targets.isOrigin(host);
            final var request = request(target, accept, atOrigin ? authorization : Optional.empty());
            final var timer =
                    Timeouts.cancelAfter(this.timeouts.answer().minusNanos(System.nanoTime() - start), request);
            try {
                final var response = this.send(request, host);
                if (response.getCode() != HttpStatus.SC_OK) {
                    dropBody(request, response);
                }
                final var next = TargetRules.redirect(target, response, host);
                if (next.isEmpty()) {
                    return this.answer(request, target, response, host, maxBytes, atOrigin);
                }
                if (redirects == MAX_REDIRECTS) {
                    throw new IOException(host + ": more than five redirects");
                }
                target = next.get();
            } catch (final IOException | RuntimeException | Error e) {
                request.cancel();
                throw e;
            } finally {
                timer.cancel(false);
            }
        }
    }

    private static HttpGet request(final URI target, final String accept, final Optional<String> authorization) {
        final var request = new HttpGet(target);
        request.setHeader(HttpHeaders.ACCEPT, accept);
        request.setHeader(HttpHeaders.ACCEPT_ENCODING, "identity");
        authorization.ifPresent(value -> request.setHeader(HttpHeaders.AUTHORIZATION, value));
        return request;
    }

    private static String basic(final Credentials login) {
        return "Basic " + Base64.getEncoder()
                .encodeToString((login.username() + ":" + login.password().reveal()).getBytes(StandardCharsets.UTF_8));
    }

    /** Sends the request and reads the head of the answer. */
    @SuppressWarnings("PMD.PreserveStackTrace") // the library's text can quote header lines and URLs
    private ClassicHttpResponse send(final HttpGet request, final String host) throws IOException {
        final var context = HttpClientContext.create();
        context.setAttribute(REQUEST, request);
        context.setAttribute(HOST, host);
        try {
            return this.client().executeOpen(null, request, context);
        } catch (final ClientProtocolException | MessageConstraintException e) {
            throw new IOException(host + ": " + e.getClass().getSimpleName());
        } catch (final IOException e) {
            throw failure(request, host, e, UpstreamUnavailableException::new);
        } catch (final IllegalStateException e) {
            // Unchecked is what the library throws once this client is closed.
            throw failure(request, host, e, IOException::new);
        }
    }

    /**
     * What a request that brought no head failed of. {@code otherwise} makes it from the text if neither an interrupt
     * nor the time limit ended the request.
     */
    private IOException failure(final HttpGet request, final String host, final Exception cause,
            final Function<String, IOException> otherwise) {
        if (cause instanceof final RefusedAddressException refused) {
            this.listener.refused(host, refused);
        }
        final var text = host + ": " + cause.getClass().getSimpleName();
        if (Thread.currentThread().isInterrupted()) {
            return new InterruptedIOException(text);
        }
        return request.isCancelled() ? new UpstreamUnavailableException(host + ": no answer in time")
                : otherwise.apply(text);
    }

    /** Reads a short body to its end, which keeps the connection for the next request, and drops a longer one. */
    private static void dropBody(final HttpGet request, final ClassicHttpResponse response) {
        final var entity = response.getEntity();
        // A 204 or 304 has none.
        if (entity != null) {
            try {
                // One more, or a body of just this length would not be seen to end.
                entity.getContent().readNBytes(MAX_UNNEEDED + 1);
            } catch (final IOException | RuntimeException ignored) {
                // The head is all that is needed, and the next line closes the connection.
            }
        }
        request.cancel();
    }

    private UpstreamAnswer answer(final HttpGet request, final URI url, final ClassicHttpResponse response,
            final String host, final long maxBytes, final boolean fromOrigin) throws IOException {
        final var status = response.getCode();
        if (status / 100 == 5 || status == 429) {
            throw new UpstreamUnavailableException(host + ": status " + status);
        }
        final var headers = Arrays.stream(response.getHeaders())
                .collect(Collectors.toMap(header -> header.getName().toLowerCase(Locale.ROOT), Header::getValue,
                        (a, b) -> a + ", " + b, HashMap::new));
        headers.remove("set-cookie");
        if (status != HttpStatus.SC_OK) {
            return new UpstreamAnswer(status, headers, OptionalLong.of(0), InputStream.nullInputStream(), fromOrigin,
                    url);
        }
        final var entity = response.getEntity();
        final var length = checkedLength(entity, host, maxBytes);
        return new UpstreamAnswer(status, headers, length, new LimitedBody(entity.getContent(), maxBytes, request, host,
                maxBytes <= SMALL_BODY ? this.timeouts.answer() : this.timeouts.body()), fromOrigin, url);
    }

    /** The length of a body that can be read, empty for a chunked one. */
    private static OptionalLong checkedLength(final HttpEntity entity, final String host, final long maxBytes)
            throws IOException {
        final var length = entity.getContentLength();
        // Without either, nobody could tell whether the head or the body was cut off.
        if (length < 0 && !entity.isChunked()) {
            throw new UpstreamUnavailableException(host + ": neither a length nor chunking");
        }
        if (length > maxBytes) {
            throw new RefusedContentException(host + ": a body larger than allowed");
        }
        return length < 0 ? OptionalLong.empty() : OptionalLong.of(length);
    }

    /** Closes every connection, also those whose body is still open. */
    @Override
    public synchronized void close() {
        this.closed = true;
        this.client.close(CloseMode.IMMEDIATE);
    }
}
