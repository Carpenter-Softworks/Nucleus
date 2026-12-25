package de.vptr.nucleus.core.upstream;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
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
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Upstream;

/** Fetches from one upstream and its allowed hosts. Safe for concurrent use. */
public final class UpstreamClient implements Closeable {

    /** For each address, and for each read of the TLS handshake. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_REASONS = 10;
    private static final int MAX_REDIRECTS = 5;

    private final CloseableHttpClient client;
    private final TargetRules targets;
    private final Optional<Credentials> credentials;

    /** Trusts the upstream's own certificate authorities if it names any, else the JVM's. */
    public UpstreamClient(final Upstream upstream, final CertificateListener listener)
            throws GeneralSecurityException, IOException {
        this(upstream, listener, InetAddress::getAllByName, CONNECT_TIMEOUT, READ_TIMEOUT);
    }

    UpstreamClient(final Upstream upstream, final CertificateListener listener, final Lookup lookup,
            final Duration connect, final Duration read) throws GeneralSecurityException, IOException {
        this.targets = new TargetRules(upstream);
        this.credentials = upstream.credentials();
        final var tls = new DefaultClientTlsStrategy(tlsContext(upstream.authorities()),
                HostnameVerificationPolicy.BUILTIN, null);
        final var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new AddressGuard(lookup, upstream.privateAddresses()))
                .setTlsSocketStrategy(reporting(tls, listener))
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.of(connect))
                        .setSocketTimeout(Timeout.of(read)).build())
                // The limits on fills bound the connections (ADR-19).
                .setMaxConnPerRoute(Integer.MAX_VALUE).setMaxConnTotal(Integer.MAX_VALUE).build();
        this.client = HttpClients.custom().setConnectionManager(connections).setUserAgent("nucleus")
                .setDefaultRequestConfig(
                        RequestConfig.custom().setAuthenticationEnabled(false).setProtocolUpgradeEnabled(false).build())
                .disableRedirectHandling().disableAutomaticRetries().disableContentCompression()
                .disableCookieManagement().build();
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
    private static TlsSocketStrategy reporting(final TlsSocketStrategy tls, final CertificateListener listener) {
        return (socket, target, port, attachment, context) -> {
            try {
                return tls.upgrade(socket, target, port, attachment, context);
            } catch (final IOException e) {
                final var chain = Stream.iterate((Throwable) e, Objects::nonNull, Throwable::getCause)
                        .limit(MAX_REASONS).toList();
                if (chain.stream().anyMatch(CertificateException.class::isInstance)) {
                    listener.rejected(target + ":" + port, new IOException(
                            chain.stream().map(Throwable::toString).collect(Collectors.joining(", caused by "))));
                }
                throw e;
            }
        };
    }

    /**
     * Returns the final answer, whatever its status, except 5xx and 429. The caller closes it.
     * <p>
     * Only https URLs of the upstream's own {@code host:port} and of its allowed hosts are fetched, and redirects are
     * followed under the same rule, at most five of them. The upstream's login goes to the {@code host:port} of its URL
     * only, and no longer once a redirect has led elsewhere.
     *
     * @param accept
     *            the {@code Accept} header
     * @param maxBytes
     *            the most the body may hold
     * @throws UpstreamUnavailableException
     *             if the next mirror may be asked (ADR-16)
     * @throws FetchDeniedException
     *             if nucleus refused, which is a security event
     * @throws IOException
     *             if the answer cannot be used
     */
    public UpstreamAnswer get(final URI url, final String accept, final long maxBytes) throws IOException {
        var target = url;
        var atOrigin = true;
        for (var redirects = 0;; redirects++) {
            final var host = this.targets.check(target);
            // Never true again after one request elsewhere, which could choose what the login is sent for.
            atOrigin &= this.targets.isOrigin(host);
            final var request = new HttpGet(target);
            request.setHeader(HttpHeaders.ACCEPT, accept);
            request.setHeader(HttpHeaders.ACCEPT_ENCODING, "identity");
            if (atOrigin) {
                this.credentials.ifPresent(login -> request.setHeader(HttpHeaders.AUTHORIZATION, basic(login)));
            }
            final var response = this.send(request, host);
            try {
                final var next = TargetRules.redirect(target, response, host);
                if (next.isEmpty()) {
                    return answer(request, response, host, maxBytes);
                }
                if (redirects == MAX_REDIRECTS) {
                    throw new IOException(host + ": more than five redirects");
                }
                target = next.get();
            } catch (final IOException e) {
                request.cancel();
                throw e;
            }
            request.cancel();
        }
    }

    private static String basic(final Credentials login) {
        return "Basic " + Base64.getEncoder()
                .encodeToString((login.username() + ":" + login.password().reveal()).getBytes(StandardCharsets.UTF_8));
    }

    /** Sends the request and reads the head of the answer. */
    @SuppressWarnings("PMD.PreserveStackTrace") // the library's text can quote header lines and URLs
    private ClassicHttpResponse send(final HttpGet request, final String host) throws IOException {
        try {
            return this.client.executeOpen(null, request, null);
        } catch (final ClientProtocolException e) {
            // The library's text quotes header lines, so it goes nowhere.
            throw new IOException(host + ": " + e.getClass().getSimpleName());
        } catch (final IOException e) {
            if (e.getCause() instanceof final FetchDeniedException denied) {
                throw denied;
            }
            throw new UpstreamUnavailableException(host + ": " + e.getClass().getSimpleName());
        }
    }

    private static UpstreamAnswer answer(final HttpGet request, final ClassicHttpResponse response, final String host,
            final long maxBytes) throws IOException {
        final var status = response.getCode();
        if (status >= 500 || status == 429) {
            throw new UpstreamUnavailableException(host + ": status " + status);
        }
        final var headers = Arrays.stream(response.getHeaders())
                .collect(Collectors.toMap(header -> header.getName().toLowerCase(Locale.ROOT), Header::getValue,
                        (a, b) -> a + ", " + b, HashMap::new));
        headers.remove("set-cookie");
        final var entity = response.getEntity();
        // A 204 or 304 has no body at all.
        if (entity == null) {
            return new UpstreamAnswer(status, headers, OptionalLong.of(0), InputStream.nullInputStream());
        }
        final var length = checkedLength(entity, host + ": status " + status, maxBytes);
        return new UpstreamAnswer(status, headers, length,
                new LimitedBody(entity.getContent(), maxBytes, request, host));
    }

    /** The length of a body that can be read, empty for a chunked one. */
    private static OptionalLong checkedLength(final HttpEntity entity, final String answer, final long maxBytes)
            throws IOException {
        final var length = entity.getContentLength();
        // Without either, nobody could tell that the body was cut off.
        if (length < 0 && !entity.isChunked()) {
            throw new IOException(answer + " with neither a length nor chunking");
        }
        if (length > maxBytes) {
            throw new IOException(answer + " with a body larger than allowed");
        }
        return length < 0 ? OptionalLong.empty() : OptionalLong.of(length);
    }

    /** Closes every connection, also those whose body is still open. */
    @Override
    public void close() {
        this.client.close(CloseMode.IMMEDIATE);
    }
}
