/*
 * Copyright © 2019, 2020, 2021, 2022, 2023, 2024, 2025, 2026, 2027 Peter Doornbosch
 *
 * This file is part of Flupke, a HTTP3 Java client and server library.
 *
 * Flupke is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 *
 * Flupke is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for
 * more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package tech.kwik.flupke;

import tech.kwik.core.DatagramSocketFactory;
import tech.kwik.core.Statistics;
import tech.kwik.core.concurrent.DaemonThreadFactory;
import tech.kwik.core.log.Logger;
import tech.kwik.flupke.impl.Http3ConnectionFactory;
import tech.kwik.flupke.impl.InterfaceBoundDatagramSocketFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;


public class Http3Client extends HttpClient implements Http3ConnectionSettings, AutoCloseable {

    private final Duration connectTimeout;
    private final Long receiveBufferSize;
    private final boolean disableCertificateCheck;
    private final int maxAdditionalPeerInitiatedUnidirectionalStreams;
    private final int maxAdditionalPeerInitiatedBidirectionalStreams;
    private final DatagramSocketFactory datagramSocketFactory;
    private final X509TrustManager trustManager;
    private final X509ExtendedKeyManager keyManager;
    private final Logger logger;
    private final Http3ConnectionFactory http3ConnectionFactory;
    private volatile Http3ClientConnection lastUsedHttp3Connection;
    private final Executor executor;
    // Only an executor that was created by this client is shut down by this client; an externally supplied one is not.
    private final ExecutorService ownExecutorService;
    private final boolean externalExecutor;
    private final boolean enableDatagram;
    private final boolean enableReliableStreamReset;

    /**
     * Creates a client that uses the default connection factory, which creates (and reuses) a QUIC connection per
     * server. Normally invoked by {@link Http3ClientBuilder}; use {@link #newBuilder()} to create a client.
     * @param connectTimeout  the timeout for setting up a QUIC connection, or null for the default
     * @param receiveBufferSize  the receive buffer size used for (bidirectional) request streams, or null for the default
     * @param disableCertificateCheck  whether to skip validation of the server certificate (insecure, for testing only)
     * @param enableDatagram  whether to enable the HTTP/3 datagram extension (RFC 9297)
     * @param enableReliableStreamReset  whether to enable the QUIC reliable stream reset extension
     * @param maxAdditionalPeerInitiatedUnidirectionalStreams  the number of server-initiated unidirectional streams
     *                                                         allowed in addition to the ones HTTP/3 itself requires
     * @param maxAdditionalPeerInitiatedBidirectionalStreams  the number of server-initiated bidirectional streams allowed
     * @param inetAddress  the local address to bind to, or null for the wildcard address
     * @param trustManager  the trust manager for validating server certificates, or null for the default
     * @param keyManager  the key manager providing the client certificate, or null when no client certificate is used
     * @param logger  the logger to use, or null for no logging
     * @param executor  the executor to use for asynchronous tasks, or null to let the client create (and manage) one
     */
    Http3Client(Duration connectTimeout, Long receiveBufferSize, boolean disableCertificateCheck, boolean enableDatagram,
                boolean enableReliableStreamReset,
                int maxAdditionalPeerInitiatedUnidirectionalStreams, int maxAdditionalPeerInitiatedBidirectionalStreams,
                InetAddress inetAddress, X509TrustManager trustManager, X509ExtendedKeyManager keyManager, Logger logger,
                Executor executor) {
        this(connectTimeout, receiveBufferSize, disableCertificateCheck, enableDatagram, enableReliableStreamReset,
                maxAdditionalPeerInitiatedUnidirectionalStreams, maxAdditionalPeerInitiatedBidirectionalStreams,
                inetAddress, trustManager, keyManager, logger, executor, null);
    }

    /**
     * Constructor for subclasses that want to use a custom connection factory.
     * @param connectTimeout  the timeout for setting up a QUIC connection, or null for the default
     * @param receiveBufferSize  the receive buffer size used for (bidirectional) request streams, or null for the default
     * @param disableCertificateCheck  whether to skip validation of the server certificate (insecure, for testing only)
     * @param enableDatagram  whether to enable the HTTP/3 datagram extension (RFC 9297)
     * @param enableReliableStreamReset  whether to enable the QUIC reliable stream reset extension
     * @param maxAdditionalPeerInitiatedUnidirectionalStreams  the number of server-initiated unidirectional streams
     *                                                         allowed in addition to the ones HTTP/3 itself requires
     * @param maxAdditionalPeerInitiatedBidirectionalStreams  the number of server-initiated bidirectional streams allowed
     * @param inetAddress  the local address to bind to, or null for the wildcard address
     * @param trustManager  the trust manager for validating server certificates, or null for the default
     * @param keyManager  the key manager providing the client certificate, or null when no client certificate is used
     * @param logger  the logger to use, or null for no logging
     * @param http3ConnectionFactory  the connection factory to use, or null for the default one
     */
    protected Http3Client(Duration connectTimeout, Long receiveBufferSize, boolean disableCertificateCheck, boolean enableDatagram,
                          boolean enableReliableStreamReset,
                          int maxAdditionalPeerInitiatedUnidirectionalStreams, int maxAdditionalPeerInitiatedBidirectionalStreams,
                          InetAddress inetAddress, X509TrustManager trustManager, X509ExtendedKeyManager keyManager, Logger logger,
                          Http3ConnectionFactory http3ConnectionFactory) {
        this(connectTimeout, receiveBufferSize, disableCertificateCheck, enableDatagram, enableReliableStreamReset,
                maxAdditionalPeerInitiatedUnidirectionalStreams, maxAdditionalPeerInitiatedBidirectionalStreams,
                inetAddress, trustManager, keyManager, logger, null, http3ConnectionFactory);
    }

    /**
     * Constructor for subclasses that want to use a custom connection factory and / or a custom executor.
     * @param connectTimeout  the timeout for setting up a QUIC connection, or null for the default
     * @param receiveBufferSize  the receive buffer size used for (bidirectional) request streams, or null for the default
     * @param disableCertificateCheck  whether to skip validation of the server certificate (insecure, for testing only)
     * @param enableDatagram  whether to enable the HTTP/3 datagram extension (RFC 9297)
     * @param enableReliableStreamReset  whether to enable the QUIC reliable stream reset extension
     * @param maxAdditionalPeerInitiatedUnidirectionalStreams  the number of server-initiated unidirectional streams
     *                                                         allowed in addition to the ones HTTP/3 itself requires
     * @param maxAdditionalPeerInitiatedBidirectionalStreams  the number of server-initiated bidirectional streams allowed
     * @param inetAddress  the local address to bind to, or null for the wildcard address
     * @param trustManager  the trust manager for validating server certificates, or null for the default
     * @param keyManager  the key manager providing the client certificate, or null when no client certificate is used
     * @param logger  the logger to use, or null for no logging
     * @param executor  the executor to use for asynchronous tasks, or null to let the client create one; an executor
     *                  that is passed in is not shut down by this client
     * @param http3ConnectionFactory  the connection factory to use, or null for the default one
     */
    protected Http3Client(Duration connectTimeout, Long receiveBufferSize, boolean disableCertificateCheck, boolean enableDatagram,
                          boolean enableReliableStreamReset,
                          int maxAdditionalPeerInitiatedUnidirectionalStreams, int maxAdditionalPeerInitiatedBidirectionalStreams,
                          InetAddress inetAddress, X509TrustManager trustManager, X509ExtendedKeyManager keyManager, Logger logger,
                          Executor executor, Http3ConnectionFactory http3ConnectionFactory) {
        this.connectTimeout = connectTimeout;
        this.receiveBufferSize = receiveBufferSize;
        this.disableCertificateCheck = disableCertificateCheck;
        this.enableDatagram = enableDatagram;
        this.enableReliableStreamReset = enableReliableStreamReset;
        this.maxAdditionalPeerInitiatedUnidirectionalStreams = maxAdditionalPeerInitiatedUnidirectionalStreams;
        this.maxAdditionalPeerInitiatedBidirectionalStreams = maxAdditionalPeerInitiatedBidirectionalStreams;
        this.trustManager = trustManager;
        this.keyManager = keyManager;
        this.logger = logger;

        if (executor != null) {
            this.executor = executor;
            this.ownExecutorService = null;
            this.externalExecutor = true;
        }
        else {
            this.ownExecutorService = Executors.newCachedThreadPool(new DaemonThreadFactory("http3"));
            this.executor = ownExecutorService;
            this.externalExecutor = false;
        }
        this.http3ConnectionFactory = http3ConnectionFactory != null? http3ConnectionFactory:
                new Http3ConnectionFactory(this, enableDatagram, enableReliableStreamReset, this.executor);
        this.datagramSocketFactory = new InterfaceBoundDatagramSocketFactory(inetAddress);
    }

    public static HttpClient newHttpClient() {
        return new Http3ClientBuilder().build();
    }

    public static Http3ClientBuilder newBuilder() {
        return new Http3ClientBuilder();
    }

    public Optional<Long> receiveBufferSize() {
        return Optional.ofNullable(receiveBufferSize);
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return Optional.empty();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return Optional.ofNullable(connectTimeout);
    }

    @Override
    public Redirect followRedirects() {
        return Redirect.NEVER;
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return Optional.empty();
    }

    @Override
    public SSLContext sslContext() {
        return null;
    }

    @Override
    public SSLParameters sslParameters() {
        return null;
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return Optional.empty();
    }

    @Override
    public Version version() {
        return null;
    }

    @Override
    public Optional<Executor> executor() {
        // Like the standard HttpClient: if no executor was set in the client's builder, the Optional is empty.
        return externalExecutor? Optional.of(executor): Optional.empty();
    }

    @Deprecated
    public boolean isDisableCertificateCheck() {
        return disableCertificateCheck;
    }

    @Override
    public boolean disableCertificateCheck() {
        return disableCertificateCheck;
    }

    @Override
    public int maxAdditionalPeerInitiatedUnidirectionalStreams() {
        return maxAdditionalPeerInitiatedUnidirectionalStreams;
    }

    @Override
    public int maxAdditionalPeerInitiatedBidirectionalStreams() {
        return maxAdditionalPeerInitiatedBidirectionalStreams;
    }

    @Override
    public X509TrustManager trustManager() {
        return trustManager;
    }

    @Override
    public X509ExtendedKeyManager keyManager() {
        return keyManager;
    }

    // The following methods override HttpClient methods added in JDK 21 (when running on JDK 21+), but must remain
    // compilable on Java 11, so they cannot be annotated with @Override.

    @SuppressWarnings("Since15")  // Since15 actually means:  "Usage of API documented as @since X+"
    public boolean awaitTermination(Duration duration) throws InterruptedException {
        return http3ConnectionFactory.awaitTermination(duration);
    }

    @SuppressWarnings("Since15")
    public boolean isTerminated() {
        return http3ConnectionFactory.isTerminated();
    }

    @SuppressWarnings("Since15")
    public void shutdown() {
        http3ConnectionFactory.shutdown();
    }

    @SuppressWarnings("Since15")
    public void shutdownNow() {
        http3ConnectionFactory.shutdownNow();
        shutdownOwnExecutor();
    }

    @SuppressWarnings("Since15")
    public void close() {
        // Same implementation as in JDK 21+
        boolean terminated = isTerminated();
        if (!terminated) {
            shutdown();
            boolean interrupted = false;
            while (!terminated) {
                try {
                    terminated = awaitTermination(Duration.ofDays(1L));
                }
                catch (InterruptedException e) {
                    if (!interrupted) {
                        interrupted = true;
                        shutdownNow();
                        if (isTerminated()) {
                            break;
                        }
                    }
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        shutdownOwnExecutor();
    }

    private void shutdownOwnExecutor() {
        if (!externalExecutor) {
            ownExecutorService.shutdown();
        }
    }

    public boolean enableDatagram() {
        return enableDatagram;
    }

    public boolean enableReliableStreamReset() {
        return enableReliableStreamReset;
    }

    public DatagramSocketFactory getDatagramSocketFactory() {
        return datagramSocketFactory;
    }

    public Logger getLogger() {
        return logger;
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) throws IOException {
        Http3ClientConnection http3Connection = getHttp3ClientConnection(request);
        return http3Connection.send(request, responseBodyHandler);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
        CompletableFuture<HttpResponse<T>> response = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                Http3ClientConnection http3Connection = getHttp3ClientConnection(request);
                http3Connection.sendAsync(request, responseBodyHandler, response);
            }
            catch (Exception e) {
                response.completeExceptionally(e);
            }
        });
        return response;
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler, HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
        throw new UnsupportedOperationException("server push is not (yet) supported");
    }

    /**
     * Sends a CONNECT request (that creates a tunnel to a remote host) and returns a HttpStream object that can be used
     * to send/receive data to/from remote host.
     *
     * https://www.rfc-editor.org/rfc/rfc9114.html#name-the-connect-method:
     * "In HTTP/2 and HTTP/3, the CONNECT method is used to establish a tunnel over a single stream."
     *
     * @param request
     * @return
     * @throws IOException
     * @throws HttpError
     */
    public HttpStream sendConnect(HttpRequest request) throws IOException, HttpError {
        Http3ClientConnection http3Connection = getHttp3ClientConnection(request);
        return http3Connection.sendConnect(request);
    }

    /**
     * Sends an Extended CONNECT request (that can be used for tunneling other protocols like websocket and webtransport).
     * See https://www.rfc-editor.org/rfc/rfc9220.html and  https://www.rfc-editor.org/rfc/rfc8441.html.
     *
     * @param request
     * @param protocol
     * @param scheme
     * @return
     * @throws IOException
     * @throws HttpError
     * @throws InterruptedException
     */
    public HttpStream sendExtendedConnect(HttpRequest request, String protocol, String scheme) throws IOException, HttpError, InterruptedException {
        Http3ClientConnection http3Connection = getHttp3ClientConnection(request);
        HttpResponse<HttpStream> connectResponse = http3Connection.sendExtendedConnectAndGetResponse(request, protocol, scheme, Duration.ofSeconds(10));
        if (connectResponse.statusCode() == 200) {
            return connectResponse.body();
        }
        else {
            return null;
        }
    }

    /**
     * Creates a new unmanaged Http3ClientConnection, irrespective of whether there already is a connection to the same host.
     * The returned Http3ClientConnection object is not yet connected, enabling the caller to set additional settings
     * before connecting.
     * @param request  the request for which the connection is to be used (used to determine the host and port)
     * @return
     * @throws IOException
     */
    public Http3ClientConnection createConnection(HttpRequest request) throws IOException {
        return http3ConnectionFactory.getConnection(request, false);
    }

    public Statistics getConnectionStatistics() {
        Http3ClientConnection connection = lastUsedHttp3Connection;
        if (connection != null) {
            return connection.getConnectionStats();
        }
        else {
            return null;
        }
    }

    private Http3ClientConnection getHttp3ClientConnection(HttpRequest request) throws IOException {
        Http3ClientConnection http3Connection = http3ConnectionFactory.getConnection(request);
        try {
            http3Connection.connect();
        }
        catch (IllegalStateException illegalState) {
            if (illegalState.getMessage() != null && illegalState.getMessage().toLowerCase().contains("cannot connect")) {
                http3ConnectionFactory.discard(http3Connection);
                http3Connection = http3ConnectionFactory.getConnection(request);
                http3Connection.connect();
            }
            else {
                throw illegalState;
            }
        }
        lastUsedHttp3Connection = http3Connection;
        return http3Connection;
    }
}
