package de.vptr.nucleus.app.fixture;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.SocketChannel;

import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;

import jakarta.ws.rs.client.ClientBuilder;

import org.apache.hc.client5.http.impl.classic.HttpClients;

import de.vptr.nucleus.core.upstream.UpstreamClient;
import io.netty.bootstrap.Bootstrap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;

/** Deliberate ways around {@code UpstreamClient}, never scanned as production code and never run. */
public final class UpstreamFixture {

    private UpstreamFixture() {
    }

    public static Object jdkClient() {
        return HttpClient.newHttpClient();
    }

    /** Never names {@code URL}, which it uses. */
    public static Object url(final URI address) throws IOException {
        return address.toURL().openStream();
    }

    public static Object urlConnectionViaSubtype(final HttpURLConnection connection) throws IOException {
        return connection.getInputStream();
    }

    public static Object socket(final String host) throws IOException {
        return new Socket(host, 443);
    }

    public static Object socketFactory() {
        return SocketFactory.getDefault();
    }

    public static Object sslSocketFactory() {
        return SSLSocketFactory.getDefault();
    }

    public static Object channel() throws IOException {
        return SocketChannel.open();
    }

    public static Object asynchronousChannel() throws IOException {
        return AsynchronousSocketChannel.open();
    }

    /** The library that {@code UpstreamClient} is built on, without its checks. */
    public static Object apacheClient() {
        return HttpClients.createDefault();
    }

    public static Object vertxClient(final Vertx vertx) {
        return vertx.createHttpClient().close();
    }

    public static Object vertxNetClient(final Vertx vertx) {
        return vertx.createNetClient().close();
    }

    public static Object nettyClient() {
        return new Bootstrap();
    }

    public static Object jaxRsClient() {
        return ClientBuilder.newClient();
    }

    public static Object upstreamClient(final UpstreamClient client) {
        return client;
    }

    /** No violation: the compiler inlines the constant. */
    public static int smallBody() {
        return UpstreamClient.SMALL_BODY;
    }

    /** No violation: this connects to nothing. */
    public static Object address(final byte[] address) throws UnknownHostException {
        return InetAddress.getByAddress(address);
    }

    /** No violation either: the client of nucleus, not an upstream. */
    public static String clientAddress(final HttpServerRequest request) {
        return request.remoteAddress().hostAddress();
    }
}
