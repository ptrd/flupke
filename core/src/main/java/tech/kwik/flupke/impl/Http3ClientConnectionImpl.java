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
package tech.kwik.flupke.impl;

import tech.kwik.core.DatagramSocketFactory;
import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.Statistics;
import tech.kwik.core.generic.VariableLengthInteger;
import tech.kwik.core.log.Logger;
import tech.kwik.core.log.NullLogger;
import tech.kwik.flupke.Http3ClientConnection;
import tech.kwik.flupke.Http3ConnectionSettings;
import tech.kwik.flupke.HttpError;
import tech.kwik.flupke.HttpStream;
import tech.kwik.qpack.Encoder;

import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import java.io.*;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static tech.kwik.flupke.impl.SettingsFrame.SETTINGS_ENABLE_CONNECT_PROTOCOL;
import static tech.kwik.flupke.impl.SettingsFrame.SETTINGS_MAX_FIELD_SECTION_SIZE;


public class Http3ClientConnectionImpl extends Http3ConnectionImpl implements Http3ClientConnection {

    public static final int MAX_DATA_FRAME_READ_CHUNK_SIZE = 8192;
    public static int DEFAULT_MAX_RECEIVED_HEADER_SIZE = 384 * 1024;  // Same as java.net.http.HttpClient uses
    public static long MAX_RECEIVED_DATA_SIZE = Long.MAX_VALUE;

    private InputStream serverPushStream;
    private Statistics connectionStats;
    private boolean ownQuicConnection;
    private boolean initialized;
    private Consumer<HttpStream> bidirectionalStreamHandler;
    private ExecutorService executorService;
    private int maxReceivedHeaderSize = DEFAULT_MAX_RECEIVED_HEADER_SIZE;
    private long maxReceivedDataSize = MAX_RECEIVED_DATA_SIZE;
    private boolean shuttingDown;
    private ReentrantLock operationCountLock;
    private Condition operationCountCondition;
    private int operationCount;
    // Set (under operationCountLock) when shutdownNow is called; volatile so it can be read without lock.
    private volatile boolean abortingNow;
    // Request streams and response bodies in progress, that must be aborted by shutdownNow; guarded by operationCountLock.
    private final Set<QuicStream> activeRequestStreams = new HashSet<>();
    private final Set<BodySubscriptionHandler<?>> activeBodies = new HashSet<>();
    // Ensures the QUIC connection is closed only once, either by shutdown(Now) or when the last request completes.
    private final AtomicBoolean disconnected = new AtomicBoolean();

    public Http3ClientConnectionImpl(String host, int port, Duration connectTimeout, Http3ConnectionSettings connectionSettings,
                                     DatagramSocketFactory datagramSocketFactory, boolean datagramEnabled, boolean reliableStreamResetEnabled,
                                     ExecutorService executorService, Logger logger) throws IOException {
        this(createQuicConnection(host, port, connectTimeout, connectionSettings, datagramSocketFactory, datagramEnabled, reliableStreamResetEnabled, logger), datagramEnabled, executorService);
        ownQuicConnection = true;
    }

    public Http3ClientConnectionImpl(QuicConnection quicConnection, boolean datagramEnabled, ExecutorService executorService) {
        super(quicConnection, datagramEnabled);
        this.executorService = Objects.requireNonNull(executorService);
        operationCountLock = new ReentrantLock();
        operationCountCondition = operationCountLock.newCondition();

        if (System.getProperty("jdk.http.maxHeaderSize") != null) {
            try {
                int propertyValue = Integer.decode(System.getProperty("jdk.http.maxHeaderSize"));
                maxReceivedHeaderSize = propertyValue > 0 ? propertyValue : Integer.MAX_VALUE;
            }
            catch (NumberFormatException e) {}
        }
        if (maxReceivedHeaderSize != Integer.MAX_VALUE) {
            addSettingsParameter(SETTINGS_MAX_FIELD_SECTION_SIZE, maxReceivedHeaderSize);
        }

        // Consumers that are on Java 25 or later, better use BodyHandlers.limiting()
        if (System.getProperty("tech.kwik.flupke.client.maxResponseSize") != null) {
            try {
                long propertyValue = Long.decode(System.getProperty("tech.kwik.flupke.client.maxResponseSize"));
                maxReceivedDataSize = propertyValue > 0 ? propertyValue : Long.MAX_VALUE;
            }
            catch (NumberFormatException e) {}
        }

        quicConnection.setPeerInitiatedStreamCallback(stream -> doAsync(() -> handleIncomingStream(stream)));
    }

    Http3ClientConnectionImpl(String host, int port, Encoder encoder) throws IOException {
        this(host, port);
        qpackEncoder = encoder;
    }

    Http3ClientConnectionImpl(String host, int port) throws IOException {
        this(host, port, DEFAULT_CONNECT_TIMEOUT, defaultConnectionSettings(), null, false, false, Executors.newCachedThreadPool(), null);
    }

    @Override
    public void connect() throws IOException {
        synchronized (this) {
            registerNewOperation();
            try {
                if (!((QuicClientConnection) quicConnection).isConnected()) {
                    ((QuicClientConnection) quicConnection).connect();
                }
                if (!initialized) {
                    startControlStream();
                    initialized = true;
                }
            }
            finally {
                boolean done = deregisterOperation();
                if (done) {
                    disconnect();
                }
            }
        }
    }

    private void disconnect() {
        assert shuttingDown;
        if (ownQuicConnection && disconnected.compareAndSet(false, true)) {
            quicConnection.close(H3_NO_ERROR, "shutdown");
        }
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) throws IOException {
        registerNewOperation();
        QuicStream httpStream = null;
        try {
            httpStream = quicConnection.createStream(true);
            trackRequestStream(httpStream);
            sendRequest(request, httpStream);
            CompletableFuture<HttpResponse<T>> response = new CompletableFuture<>();
            receiveResponse(request, responseBodyHandler, httpStream, response);
            return response.get();
        }
        catch (InterruptedException e) {
            throw new IOException("Interrupted while waiting for response", e);
        }
        catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw asShutdownNowIfAborting((IOException) cause);
            }
            else {
                throw new IOException("Error while getting response: " + cause, cause);
            }
        }
        catch (IOException e) {
            throw asShutdownNowIfAborting(e);
        }
        catch (ConnectionError e) {
            connectionError(e.getHttp3ErrorCode());
            throw new ProtocolException("H3 connection error: " + e.getHttp3ErrorCode());
        }
        catch (MalformedResponseException e) {
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-malformed-requests-and-resp
            // "Malformed requests or responses that are detected MUST be treated as a stream error of type H3_MESSAGE_ERROR."
            streamError(H3_MESSAGE_ERROR, httpStream);
            throw new ProtocolException("H3 stream error: H3_MESSAGE_ERROR");
        }
        catch (HttpError e) {
            return new Http3Response<>(request, e.getStatusCode(), HttpHeaders.of(Map.of(), (a,b) -> true), null);
        }
        finally {
            untrackRequestStream(httpStream);
            boolean done = deregisterOperation();
            if (done) {
                disconnect();
            }
        }
    }

    public <T> void sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler, CompletableFuture<HttpResponse<T>> result) {
        try {
            registerNewOperation();
        }
        catch (IOException closed) {
            result.completeExceptionally(closed);
            return;
        }
        QuicStream httpStream = null;
        try {
            httpStream = quicConnection.createStream(true);
            trackRequestStream(httpStream);
            sendRequest(request, httpStream);
            receiveResponse(request, responseBodyHandler, httpStream, result);
        }
        catch (IOException e) {
            result.completeExceptionally(asShutdownNowIfAborting(e));
        }
        catch (ConnectionError e) {
            connectionError(e.getHttp3ErrorCode());
            result.completeExceptionally(new ProtocolException("H3 connection error: " + e.getHttp3ErrorCode()));
        }
        catch (MalformedResponseException e) {
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-malformed-requests-and-resp
            // "Malformed requests or responses that are detected MUST be treated as a stream error of type H3_MESSAGE_ERROR."
            streamError(H3_MESSAGE_ERROR, httpStream);
            result.completeExceptionally(new ProtocolException("H3 stream error: " + H3_MESSAGE_ERROR));
        }
        catch (HttpError e) {
            result.complete(new Http3Response<>(request, e.getStatusCode(), HttpHeaders.of(Map.of(), (a,b) -> true), null));
        }
        finally {
            untrackRequestStream(httpStream);
            boolean done = deregisterOperation();
            if (done) {
                disconnect();
            }
        }
    }

    /**
     * Initiates an orderly shutdown of this connection: requests that are in progress are allowed to complete, but no
     * new requests are accepted.
     * When no requests are in progress (anymore), the underlying QUIC connection is closed (with H3_NO_ERROR): either
     * immediately by this method, or as soon as the last request that was in progress completes. Note that this also
     * terminates streams that were created with a CONNECT request (e.g. tunnels or WebTransport sessions), as these
     * are not considered requests in progress. A QUIC connection that was passed to the constructor (i.e. not created
     * by this object) is not closed.
     * This method does not wait for requests to complete (use {@link #awaitTermination(Duration)} for that). Calling it
     * more than once has no additional effect.
     */
    public void shutdown() {
        boolean mustDisconnect;
        operationCountLock.lock();
        try {
            mustDisconnect = !shuttingDown && operationCount == 0;
            shuttingDown = true;
        }
        finally {
            operationCountLock.unlock();
        }
        if (mustDisconnect) {
            disconnect();
        }
    }

    /**
     * Initiates an immediate shutdown of this connection: no new requests are accepted and requests that are in
     * progress are aborted. Their streams are reset (and reading is aborted) with H3_REQUEST_CANCELLED, which lets
     * pending reads and writes fail; response bodies that are still being received are completed exceptionally, even
     * when the body subscriber is not requesting data. Requests that are aborted fail with an IOException with message
     * "shutdownNow". A QUIC connection created by this object is closed immediately (with H3_NO_ERROR), which also
     * aborts a connect that is in progress; a QUIC connection that was passed to the constructor is not closed.
     * This method does not wait for the aborted requests to complete (use {@link #awaitTermination(Duration)} for
     * that). Calling it more than once has no additional effect; it can be called after {@link #shutdown()}.
     */
    public void shutdownNow() {
        List<QuicStream> streams;
        List<BodySubscriptionHandler<?>> bodies;
        operationCountLock.lock();
        try {
            if (abortingNow) {
                // Streams and bodies registered after the first call are aborted when registered.
                return;
            }
            shuttingDown = true;
            abortingNow = true;
            streams = new ArrayList<>(activeRequestStreams);
            bodies = new ArrayList<>(activeBodies);
        }
        finally {
            operationCountLock.unlock();
        }
        // Outside the lock: aborting may complete operations, which requires the lock.
        streams.forEach(Http3ClientConnectionImpl::abortStream);
        bodies.forEach(BodySubscriptionHandler::abort);
        disconnect();
    }

    /**
     * Blocks until all requests that are in progress have completed after a shutdown request, or the given duration
     * elapses, or the current thread is interrupted, whichever happens first.
     * A request is completed when its response has been received completely, i.e. when the body of the
     * {@link HttpResponse.BodySubscriber} has completed (normally or exceptionally). Note that for body handlers that
     * provide the body before it is received, like {@link HttpResponse.BodyHandlers#ofInputStream()}, this method does
     * not wait for the body to be read. Streams that were created with a CONNECT request are not taken into account.
     * If the duration is zero or negative, this method does not wait, but only checks whether all requests have
     * completed.
     * If shutdown has not been called before or during this call and no requests are in progress, this method returns
     * false immediately, without waiting for the given duration.
     * @param duration  the maximum time to wait
     * @return true if shutdown has been called and all requests have completed, false if the duration elapsed before
     * that or shutdown has not been called
     * @throws InterruptedException  if interrupted while waiting
     * @throws ArithmeticException  if the duration is too large to be expressed in nanoseconds (approximately 292 years)
     */
    public boolean awaitTermination(Duration duration) throws InterruptedException {
        long remainingNanos = duration.toNanos();
        operationCountLock.lock();
        try {
            while (operationCount != 0 && remainingNanos > 0) {
                remainingNanos = operationCountCondition.awaitNanos(remainingNanos);
            }
            return operationCount == 0 && shuttingDown;  // Return false if shutdown hasn't been called before or during this call.
        }
        finally {
            operationCountLock.unlock();
        }
    }

    /**
     * Returns whether shutdown has been called and all requests that were in progress have completed; does not block
     * (other than to acquire the lock). See {@link #awaitTermination(Duration)} for when a request is completed.
     * @return true if shutdown has been called and all requests have completed
     */
    public boolean isTerminated() {
        operationCountLock.lock();
        try {
            return operationCount == 0 && shuttingDown;
        }
        finally {
            operationCountLock.unlock();
        }
    }

    private static QuicConnection createQuicConnection(String host, int port, Duration connectTimeout, Http3ConnectionSettings connectionSettings, DatagramSocketFactory datagramSocketFactory, boolean enableQuicDatagram, boolean enableReliableStreamReset, Logger logger) throws SocketException, UnknownHostException {
        QuicClientConnection.Builder builder = QuicClientConnection.newBuilder();
        try {
            builder.uri(new URI("//" + host + ":" + port));
        }
        catch (URISyntaxException e) {
            // Impossible
            throw new RuntimeException();
        }
        builder.version(determinePreferredQuicVersion());
        builder.connectTimeout(connectTimeout);
        builder.applicationProtocol("h3");
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-unidirectional-streams
        // "Therefore, the transport parameters sent by both clients and servers MUST allow the peer to create at least
        //  three unidirectional streams. These transport parameters SHOULD also provide at least 1,024 bytes of
        //  flow-control credit to each unidirectional stream."
        builder.maxOpenPeerInitiatedUnidirectionalStreams(3 + connectionSettings.maxAdditionalPeerInitiatedUnidirectionalStreams());
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-bidirectional-streams
        // "HTTP/3 does not use server-initiated bidirectional streams, though an extension could define a use for
        //  these streams."
        builder.maxOpenPeerInitiatedBidirectionalStreams(0 + connectionSettings.maxAdditionalPeerInitiatedBidirectionalStreams());
        if (connectionSettings.disableCertificateCheck()) {
            builder.noServerCertificateCheck();
        }
        if (connectionSettings.trustManager() != null) {
            builder.customTrustManager(connectionSettings.trustManager());
        }
        if (connectionSettings.keyManager() != null) {
            builder.clientKeyManager(connectionSettings.keyManager());
        }

        builder.socketFactory(datagramSocketFactory);
        builder.logger(logger != null? logger: new NullLogger());
        if (enableQuicDatagram) {
            builder.enableDatagramExtension();
        }
        if (enableReliableStreamReset) {
            builder.enableReliableStreamReset();
        }
        return builder.build();
    }

    private void sendRequest(HttpRequest request, QuicStream httpStream) throws IOException {
        OutputStream requestStream = httpStream.getOutputStream();

        // https://www.rfc-editor.org/rfc/rfc9114.html#name-request-pseudo-header-field
        // "All HTTP/3 requests MUST include exactly one value for the :method, :scheme, and :path pseudo-header fields,
        //  unless the request is a CONNECT request;"
        // "If the :scheme pseudo-header field identifies a scheme that has a mandatory authority component (including
        //  "http" and "https"), the request MUST contain either an :authority pseudo-header field or a Host header field."
        Map<String, String> pseudoHeaders = Map.of(
                ":method", request.method(),
                ":scheme", "https",
                ":authority", extractAuthority(request.uri()),
                ":path", extractPath(request.uri())
        );
        HeadersFrame headersFrame = new HeadersFrame(request.headers(), pseudoHeaders);
        requestStream.write(headersFrame.toBytes(qpackEncoder));

        if (request.bodyPublisher().isPresent()) {
            Flow.Subscriber<ByteBuffer> subscriber = new Flow.Subscriber<>() {

                private Flow.Subscription subscription;

                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    this.subscription = subscription;
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ByteBuffer item) {
                    try {
                        DataFrame dataFrame = new DataFrame(item);
                        dataFrame.writeTo(requestStream);
                    }
                    catch (IOException e) {
                        // Stop receiving data from publisher.
                        subscription.cancel();
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    // Publisher is unable to provide all data.
                    // Ignore
                }

                @Override
                public void onComplete() {
                    try {
                        // Not really necessary, because Kwik probably already sent all data frames.
                        requestStream.flush();
                    } catch (IOException e) {
                        // Ignore
                    }
                }
            };
            request.bodyPublisher().get().subscribe(subscriber);
        }

        requestStream.close();
    }

    private <T> void receiveResponse(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler, QuicStream httpStream,
                                     CompletableFuture<HttpResponse<T>> response) throws IOException, MalformedResponseException, HttpError, ConnectionError {
        InputStream responseStream = httpStream.getInputStream();
        ResponseFramesSequenceChecker frameSequenceChecker = new ResponseFramesSequenceChecker(httpStream);

        HeadersFrame headersFrame = readHeadersFrame(responseStream, frameSequenceChecker);
        HttpResponseInfo responseInfo = new HttpResponseInfo(headersFrame);

        HttpResponse.BodySubscriber<T> bodySubscriber = responseBodyHandler.apply(responseInfo);
        if (bodySubscriber == null) {
            httpStream.abortReading(H3_REQUEST_CANCELLED);
            throw new IllegalArgumentException("Body handler returned null body subscriber.");
        }
        BodySubscriptionHandler bodySubscriptionHandler = new BodySubscriptionHandler(httpStream, frameSequenceChecker, bodySubscriber, responseInfo);
        bodySubscriber.onSubscribe(bodySubscriptionHandler);
        // Only after onSubscribe, as shutdownNow may signal an error to the subscriber.
        trackBody(bodySubscriptionHandler);

        CompletionStage<T> bodyCompletion = bodySubscriber.getBody();
        registerOperation();
        bodyCompletion.whenComplete((body, error) -> {
            try {
                if (error == null) {
                    response.complete(new Http3Response<>(
                            request,
                            responseInfo.statusCode(),
                            responseInfo.headers(),
                            body));
                } else {
                    response.completeExceptionally(error);
                }
            }
            finally {
                untrackBody(bodySubscriptionHandler);
                boolean done = deregisterOperation();
                if (done) {
                    disconnect();
                }
            }
        });
    }

    private HeadersFrame readHeadersFrame(InputStream responseStream, ResponseFramesSequenceChecker frameSequenceChecker) throws IOException, ConnectionError {
        try {
            // PushbackInputStream only buffers the unread bytes, so it's safe to use it as a temporary wrapper for the
            // input stream (as long as all unread bytes are re-read before returning from this method).
            PushbackInputStream inputStream = new PushbackInputStream(responseStream, 8);
            long frameType = skipUnknownFramesBeforeHeaders(inputStream);
            if (frameType != FRAME_TYPE_HEADERS) {
                // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.1
                // "Receipt of an invalid sequence of frames MUST be treated as a connection error of type H3_FRAME_UNEXPECTED."
                throw new ConnectionError(H3_FRAME_UNEXPECTED);
            }
            HeadersFrame headersFrame = readHeadersFrame(inputStream, maxReceivedHeaderSize);
            frameSequenceChecker.gotHeader();
            return headersFrame;
        }
        catch (EOFException e) {
            throw new ConnectionError(H3_FRAME_ERROR);
        }
    }

    private HeadersFrame readHeadersFrame(PushbackInputStream inputStream, long maxHeadersFrameSize) throws IOException {
        long frameType = VariableLengthInteger.parseLong(inputStream);
        assert frameType == FRAME_TYPE_HEADERS;
        int payloadLength = VariableLengthInteger.parse(inputStream);

        if (payloadLength > maxHeadersFrameSize) {
            throw new ProtocolException("max header size exceeded");
        }
        try {
            return new HeadersFrame().parsePayload(readExact(inputStream, payloadLength), qpackDecoder, maxHeadersFrameSize);
        }
        catch (MaxHeaderSizeExceededException tooLarge) {
            throw new ProtocolException("max header size exceeded");
        }
    }

    void registerServerInitiatedStream(QuicStream stream) {
        handleUnidirectionalStream(stream);
    }

    @Override
    public void registerBidirectionalStreamHandler(Consumer<HttpStream> streamHandler) {
        bidirectionalStreamHandler = streamHandler;
    }
    
    @Override
    protected void registerStandardStreamHandlers() {
        super.registerStandardStreamHandlers();
        unidirectionalStreamHandler.put((long) STREAM_TYPE_PUSH_STREAM, httpStream -> setServerPushStream(httpStream.getInputStream()));
    }

    private void setServerPushStream(InputStream stream) {
        serverPushStream = stream;
    }

    private void doAsync(Runnable task) {
        executorService.submit(task);
    }

    private static QuicConnection.QuicVersion determinePreferredQuicVersion() {
        String quicVersionEnvVar = System.getenv("QUIC_VERSION");
        if (quicVersionEnvVar != null) {
            quicVersionEnvVar = quicVersionEnvVar.trim().toLowerCase();
            if (quicVersionEnvVar.equals("1")) {
                return QuicConnection.QuicVersion.V1;
            }
            if (quicVersionEnvVar.equals("2")) {
                return QuicConnection.QuicVersion.V2;
            }
            System.err.println("Unsupported QUIC version '" + quicVersionEnvVar + "'; should be one of: 1, 2");
        }
        return QuicConnection.QuicVersion.V1;
    }

    public int getServerQpackMaxTableCapacity() {
        return peerQpackMaxTableCapacity;
    }

    public int getServerQpackBlockedStreams() {
        return peerQpackBlockedStreams;
    }

    public void setReceiveBufferSize(long receiveBufferSize) {
        quicConnection.setDefaultBidirectionalStreamReceiveBufferSize(receiveBufferSize);
    }

    @Override
    public Statistics getConnectionStats() {
        return quicConnection.getStats();
    }

    @Override
    public HttpStream sendConnect(HttpRequest request) throws IOException, HttpError {
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-the-connect-method
        // "A CONNECT request MUST be constructed as follows:
        //  - The :method pseudo-header field is set to "CONNECT"
        //  - The :scheme and :path pseudo-header fields are omitted
        //  - The :authority pseudo-header field contains the host and port to connect to (equivalent to the authority-form of the request-target of CONNECT requests; see Section 7.1 of [HTTP])."
        HeadersFrame headersFrame = new HeadersFrame(request.headers(), Map.of(
                ":authority", extractAuthority(request.uri()),
                ":method", "CONNECT"));

        return createHttpStreamWithHeaders(request, headersFrame).body();
    }

    @Override
    public HttpStream sendExtendedConnect(HttpRequest request, String protocol, String scheme, Duration settingsFrameTimeout) throws InterruptedException, HttpError, IOException {
        return sendExtendedConnectAndGetResponse(request, protocol, scheme, settingsFrameTimeout).body();
    }

    @Override
    public HttpResponse<HttpStream> sendExtendedConnectAndGetResponse(HttpRequest request, String protocol, String scheme, Duration settingsFrameTimeout) throws InterruptedException, HttpError, IOException {
        checkNotShuttingDown();  // Fail fast, instead of waiting for the SETTINGS frame first
        if (! settingsFrameReceived.await(settingsFrameTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
            throw new ProtocolException("No SETTINGS frame received in time.");
        }
        if (! isEnableConnectProtocol()) {
            throw new ProtocolException("Server does not support Extended Connect (RFC 9220).");
        }

        // https://www.rfc-editor.org/rfc/rfc8441#section-4
        // "A new pseudo-header field :protocol MAY be included on request HEADERS indicating the desired protocol to be
        //  spoken on the tunnel created by CONNECT. The pseudo-header field is single valued and contains a value from
        //  the "Hypertext Transfer Protocol (HTTP) Upgrade Token Registry located at <https://www.iana.org/assignments/http-upgrade-tokens/>"
        // "On requests that contain the :protocol pseudo-header field, the :scheme and :path pseudo-header fields of
        //  the target URI (see Section 5) MUST also be included."
        HeadersFrame headersFrame = new HeadersFrame(request.headers(), Map.of(
                ":authority", extractAuthority(request.uri()),
                ":method", "CONNECT",
                ":protocol", protocol,
                ":scheme", scheme,
                ":path", extractPath(request.uri())));

        return createHttpStreamWithHeaders(request, headersFrame);
    }

    private boolean isEnableConnectProtocol() {
        return getPeerSettingsParameter(SETTINGS_ENABLE_CONNECT_PROTOCOL).orElse(0L) == 1L;
    }

    @Override
    protected void handleBidirectionalStream(QuicStream quicStream) {
        if (bidirectionalStreamHandler != null) {
            bidirectionalStreamHandler.accept(wrap(quicStream));
        }
        else {
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-bidirectional-streams
            // "Clients MUST treat receipt of a server-initiated bidirectional stream as a connection error of type
            //  H3_STREAM_CREATION_ERROR unless such an extension has been negotiated."
            connectionError(H3_STREAM_CREATION_ERROR);
        }
    }

    private HttpResponse<HttpStream> createHttpStreamWithHeaders(HttpRequest request, HeadersFrame headersFrame) throws IOException, HttpError {
        checkNotShuttingDown();
        QuicStream httpStream = quicConnection.createStream(true);
        httpStream.getOutputStream().write(headersFrame.toBytes(qpackEncoder));
        httpStream.getOutputStream().flush();

        // PushbackInputStream only buffers the unread bytes, so it's safe to use it as a temporary wrapper for the
        // input stream (as long as all unread bytes are re-read before returning from this method).
        PushbackInputStream inputStream = new PushbackInputStream(httpStream.getInputStream(), 8);
        long frameType = executing(() -> {
            try {
                return skipUnknownFramesBeforeHeaders(inputStream);
            }
            catch (ConnectionError e) {
                connectionError(e.getHttp3ErrorCode());
                throw new ProtocolException("H3 connection error: " + e.getHttp3ErrorCode());
            }
        }).convert(EOFException.class, () -> new ProtocolException());
        if (frameType == FRAME_TYPE_HEADERS) {
            HeadersFrame responseFrame = readHeadersFrame(inputStream, maxReceivedHeaderSize);
            HttpResponseInfo responseInfo;
            try {
                responseInfo = new HttpResponseInfo((HeadersFrame) responseFrame);
            }
            catch (MalformedResponseException e) {
                throw new ProtocolException("Malformed response from server: missing status code");
            }
            int statusCode = responseInfo.statusCode();
            if (statusCode >= 200 && statusCode < 300) {
                return new Http3Response<>(request, statusCode, responseInfo.headers(), new HttpStreamImpl(httpStream));
            }
            else {
                throw new HttpError("CONNECT request failed", statusCode);
            }
        }
        else {
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.1
            // "Receipt of an invalid sequence of frames MUST be treated as a connection error of type H3_FRAME_UNEXPECTED."
            connectionError(H3_FRAME_UNEXPECTED);
            throw new ProtocolException("Expected headers frame, got frame type " + frameType);
        }
    }

    /**
     * Usage: execute(action).convert(exceptionType, replacement)
     * Executes the given action and, if it throws an exception of the given type, replaces it by the exception
     * created by the given supplier (with the original exception as cause). Other exceptions are propagated as is.
     */
    private static <T> ExceptionConverter<T> executing(IOSupplier<T> action) {
        return new ExceptionConverter<>(action);
    }

    @FunctionalInterface
    private interface IOSupplier<T> {
        T get() throws IOException;
    }

    private static class ExceptionConverter<T> {
        private final IOSupplier<T> action;

        ExceptionConverter(IOSupplier<T> action) {
            this.action = action;
        }

        <X extends IOException> T convert(Class<? extends IOException> exceptionType, Supplier<X> replacement) throws IOException {
            try {
                return action.get();
            }
            catch (IOException exception) {
                if (exceptionType.isInstance(exception)) {
                    X replacementException = replacement.get();
                    replacementException.initCause(exception);
                    throw replacementException;
                }
                throw exception;
            }
        }
    }

    static String extractPath(URI uri) {
        String path = uri.getPath();
        if (path.isBlank()) {
            path = "/";
        }
        if (uri.getQuery() != null && !uri.getQuery().isEmpty()) {
            path = path + "?" + uri.getQuery();
        }
        return path;
    }

    static String extractAuthority(URI uri) {
        int port = uri.getPort();
        if (port <= 0) {
            port = Http3ClientConnectionImpl.DEFAULT_HTTP3_PORT;
        }
        return uri.getHost() + ":" + port;
    }

    /**
     * Registers a new operation, unless shutdown has been called. Checking for shutdown and registering is atomic with
     * respect to shutdown, so awaitTermination cannot return true while a request is being started.
     * @throws IOException  when shutdown has been called
     */
    private void registerNewOperation() throws IOException {
        operationCountLock.lock();
        try {
            if (shuttingDown) {
                throw new IOException("closed");
            }
            operationCount++;
        }
        finally {
            operationCountLock.unlock();
        }
    }

    /**
     * Checks that shutdown has not been called, without registering an operation.
     * @throws IOException  when shutdown has been called
     */
    private void checkNotShuttingDown() throws IOException {
        operationCountLock.lock();
        try {
            if (shuttingDown) {
                throw new IOException("closed");
            }
        }
        finally {
            operationCountLock.unlock();
        }
    }

    /**
     * Registers (additional) work for an opereation that is already in progress; is not refused when shutdown has been
     * called, as requests that were started before shutdown must be able to complete.
     */
    private void registerOperation() {
        operationCountLock.lock();
        try {
            operationCount++;
        }
        finally {
            operationCountLock.unlock();
        }
    }

    private boolean deregisterOperation() {
        operationCountLock.lock();
        try {
            operationCount--;
            if (operationCount == 0) {
                operationCountCondition.signalAll();
            }
            return shuttingDown && operationCount == 0;
        }
        finally {
            operationCountLock.unlock();
        }
    }

    /**
     * Registers a request stream, so it can be aborted by shutdownNow; if shutdownNow has already been called, the
     * stream is aborted right away (which covers a request that was started just before shutdownNow was called).
     */
    private void trackRequestStream(QuicStream stream) {
        operationCountLock.lock();
        try {
            if (!abortingNow) {
                activeRequestStreams.add(stream);
                return;
            }
        }
        finally {
            operationCountLock.unlock();
        }
        // If it gets here, abortingNow is (was) true
        abortStream(stream);
    }

    private void untrackRequestStream(QuicStream stream) {
        if (stream != null) {
            operationCountLock.lock();
            try {
                activeRequestStreams.remove(stream);
            }
            finally {
                operationCountLock.unlock();
            }
        }
    }

    /**
     * Registers a response body that is being received, so it can be aborted by shutdownNow; if shutdownNow has
     * already been called, the body is aborted right away.
     */
    private void trackBody(BodySubscriptionHandler<?> body) {
        operationCountLock.lock();
        try {
            if (!abortingNow) {
                activeBodies.add(body);
                return;
            }
        }
        finally {
            operationCountLock.unlock();
        }
        // If it gets here, abortingNow is (was) true
        body.abort();
    }

    private void untrackBody(BodySubscriptionHandler<?> body) {
        operationCountLock.lock();
        try {
            activeBodies.remove(body);
        }
        finally {
            operationCountLock.unlock();
        }
    }

    private static void abortStream(QuicStream stream) {
        // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.1.1
        // "Implementations SHOULD cancel requests by abruptly terminating any directions of a stream that are still
        //  open. To do so, an implementation resets the sending parts of streams and aborts reading on the receiving
        //  arts of streams; ()"
        // "Client SHOULD use the error code H3_REQUEST_CANCELLED to cancel requests. "
        stream.abortReading(H3_REQUEST_CANCELLED);
        stream.resetStream(H3_REQUEST_CANCELLED);
    }

    /**
     * When shutdownNow has been called, the given exception (most likely caused by the stream being aborted) is
     * replaced by an exception that makes clear that the request was aborted by shutdownNow.
     */
    private IOException asShutdownNowIfAborting(IOException exception) {
        if (abortingNow && !exception.getMessage().equals("shutdownNow")) {
            return new IOException("shutdownNow");
        }
        return exception;
    }
    private static Http3ConnectionSettings defaultConnectionSettings() {
        return new Http3ConnectionSettings() {
            @Override
            public boolean disableCertificateCheck() {
                return false;
            }

            @Override
            public X509TrustManager trustManager() {
                return null;
            }

            @Override
            public X509ExtendedKeyManager keyManager() {
                return null;
            }

            @Override
            public int maxAdditionalPeerInitiatedUnidirectionalStreams() {
                return 0;
            }

            @Override
            public int maxAdditionalPeerInitiatedBidirectionalStreams() {
                return 0;
            }
        };
    }

    private static class HttpResponseInfo implements HttpResponse.ResponseInfo {
        private HttpHeaders headers;
        private final int statusCode;

        public HttpResponseInfo(HeadersFrame headersFrame) throws MalformedResponseException {
            headers = headersFrame.headers();
            String statusCodeHeader = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_STATUS);
            if (statusCodeHeader != null && isNumeric(statusCodeHeader)) {
                statusCode = Integer.parseInt(statusCodeHeader);
            }
            else {
                // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.3.2
                // "This pseudo-header field MUST be included in all responses; otherwise, the response is malformed (see Section 4.1.2)."
                throw new MalformedResponseException("missing or invalid status code");
            }
        }

        @Override
        public int statusCode() {
           return statusCode;
        }

        @Override
        public HttpHeaders headers() {
            return headers;
        }

        @Override
        public HttpClient.Version version() {
            return null;
        }

        public void add(HeadersFrame headersFrame) {
            Map<String, List<String>> mergedHeadersMap = new HashMap<>();
            mergedHeadersMap.putAll(headers.map());
            mergedHeadersMap.putAll(headersFrame.headers().map());
            headers = HttpHeaders.of(mergedHeadersMap, (a,b) -> true);
        }

        private boolean isNumeric(String value) {
            try {
                Integer.parseInt(value);
                return true;
            } catch (NumberFormatException e) {
                return false;
            }
        }
    }

    private static class ResponseFramesSequenceChecker {
        enum ResponseStatus {
            INITIAL,
            GOT_HEADER,
            GOT_HEADER_AND_DATA,
            GOT_HEADER_AND_DATA_AND_TRAILING_HEADER,
        };

        private ResponseStatus status = ResponseStatus.INITIAL;
        private final long streamId;

        public ResponseFramesSequenceChecker(QuicStream httpStream) {
            streamId = httpStream.getStreamId();
        }

        void gotHeader() throws ConnectionError {
            if (status == ResponseStatus.INITIAL) {
                status = ResponseStatus.GOT_HEADER;
            }
            else if (status == ResponseStatus.GOT_HEADER) {
                invalidFrameSequence("Header frame is not allowed after initial header frame.");
            }
            else if (status == ResponseStatus.GOT_HEADER_AND_DATA) {
                status = ResponseStatus.GOT_HEADER_AND_DATA_AND_TRAILING_HEADER;
            }
            else if (status == ResponseStatus.GOT_HEADER_AND_DATA_AND_TRAILING_HEADER) {
                invalidFrameSequence("Header frame is not allowed after trailing header frame.");
            }
        }

        public void gotData() throws ConnectionError {
            if (status == ResponseStatus.INITIAL) {
                invalidFrameSequence("Missing header frame.");
            }
            else if (status == ResponseStatus.GOT_HEADER) {
                status = ResponseStatus.GOT_HEADER_AND_DATA;
            }
            else if (status == ResponseStatus.GOT_HEADER_AND_DATA) {
                // No status change
            }
            else if (status == ResponseStatus.GOT_HEADER_AND_DATA_AND_TRAILING_HEADER) {
                invalidFrameSequence("Data frame not allowed after trailing header frame.");
            }
        }

        public void gotOther(Long frameType) throws ConnectionError {
            if (! unknownFrameType(frameType) || isReservedHttp2FrameType(frameType)) {
                invalidFrameSequence("Only header and body frames are allowed on response stream.");
            }
        }

        public void done() throws ConnectionError {
            if (status == ResponseStatus.INITIAL) {
                invalidFrameSequence("Missing header frame.");
            }
        }

        private void invalidFrameSequence(String error) throws ConnectionError {
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.1
            // "Receipt of an invalid sequence of frames MUST be treated as a connection error of type H3_FRAME_UNEXPECTED."
            throw new ConnectionError(H3_FRAME_UNEXPECTED, streamId, error);
        }
    }

    private class BodySubscriptionHandler<T> implements Flow.Subscription {
        private final QuicStream httpStream;
        private final ResponseFramesSequenceChecker frameSequenceChecker;
        private final HttpResponse.BodySubscriber<T> bodySubscriber;
        private final HttpResponseInfo responseInfo;
        private final DataFramesReader dataFramesReader;
        private final ExecutorService executor;
        private volatile IOException bodyReadException;
        // Ensures the subscriber receives at most one terminal signal (onComplete or onError), e.g. when reading fails
        // because shutdownNow aborted the stream, while shutdownNow also signals an error.
        private final AtomicBoolean terminated = new AtomicBoolean();

        public BodySubscriptionHandler(QuicStream httpStream, ResponseFramesSequenceChecker frameSequenceChecker,
                                       HttpResponse.BodySubscriber bodySubscriber, HttpResponseInfo responseInfo) {
            this.httpStream = httpStream;
            this.frameSequenceChecker = frameSequenceChecker;
            this.bodySubscriber = bodySubscriber;
            this.responseInfo = responseInfo;
            dataFramesReader = new DataFramesReader(httpStream.getInputStream(), maxReceivedDataSize, this::handleNonDataFrame,
                    this::gotDataFrame);
            executor = Executors.newSingleThreadExecutor();  // Intentionally using a single thread executor to have thread confinement for reading body data
        }

        @Override
        public void request(long n) {
            try {
                executor.submit(() -> {
                    try {
                        sendData(n);
                    }
                    catch (Throwable e) {
                        signalError(e);
                    }
                });
            }
            catch (RejectedExecutionException alreadyTerminated) {
                // A terminal signal has been sent (or is being sent), so requesting more has no effect.
            }
        }

        private void sendData(long n) {
            try {
                int bytesRead;
                do {
                    byte[] buffer = new byte[MAX_DATA_FRAME_READ_CHUNK_SIZE];
                    int totalRead = 0;
                    do {
                        bytesRead = dataFramesReader.read(buffer, totalRead, buffer.length - totalRead);
                        if (bytesRead > 0) {
                            totalRead += bytesRead;
                        }
                    }
                    while (bytesRead > 0 && totalRead < buffer.length);

                    if (totalRead > 0) {
                        n--;
                        bodySubscriber.onNext(List.of(ByteBuffer.wrap(buffer, 0, totalRead)));
                    }
                } while (n > 0 && bytesRead > 0);

                dataFramesReader.checkForConnectionError();

                if (bytesRead < 0) {
                    // End of stream
                    frameSequenceChecker.done();
                    signalComplete();
                }
            }
            catch (IOException e) {
                bodyReadException = asShutdownNowIfAborting(e);
                signalError(bodyReadException);
            }
            catch (ConnectionError e) {
                connectionError(e.getHttp3ErrorCode());
                bodyReadException = new EOFException();
                signalError(bodyReadException);
            }
        }

        @Override
        public void cancel() {
            httpStream.abortReading(H3_REQUEST_CANCELLED);
            signalComplete();
        }

        /**
         * Aborts receiving the body, because of shutdownNow: resets the stream and signals an error to the subscriber.
         * The error is signalled on the executor, to keep the subscriber's signals serialized; if a read is in progress,
         * it fails because the stream is aborted (and signals the error itself), so the signal below is not sent.
         */
        void abort() {
            abortStream(httpStream);
            try {
                executor.submit(() -> signalError(new IOException("shutdownNow")));
            }
            catch (RejectedExecutionException alreadyTerminated) {
                // Body is already completed
            }
        }

        private void signalComplete() {
            if (terminated.compareAndSet(false, true)) {
                bodySubscriber.onComplete();
            }
            dispose();
        }

        private void signalError(Throwable error) {
            if (terminated.compareAndSet(false, true)) {
                bodySubscriber.onError(error);
            }
            dispose();
        }

        private void dispose() {
            executor.shutdown();
        }

        private void handleNonDataFrame(Long frameType, PushbackInputStream inputStream) {
            if (frameType == FRAME_TYPE_HEADERS) {
                try {
                    inputStream.unread(FRAME_TYPE_HEADERS);
                    Http3Frame frame = readHeadersFrame(inputStream, frameSequenceChecker);
                    addTrailingHeaders((HeadersFrame) frame);
                }
                catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                catch (ConnectionError e) {
                    throw new UncheckedConnectionError(e);
                }
            }
            else {
                try {
                    frameSequenceChecker.gotOther(frameType);
                    // If it gets here, the frame can and should be ignored.
                    long frameLength = VariableLengthInteger.parseLong(inputStream);
                    // Must skip exactly, so that a truncated frame is detected (and treated as a connection error).
                    skipExact(inputStream, frameLength);
                }
                catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                catch (ConnectionError e) {
                    throw new UncheckedConnectionError(e);
                }
            }
        }

        private void gotDataFrame(long dataFrameLength) {
            try {
                frameSequenceChecker.gotData();
            }
            catch (ConnectionError e) {
                throw new UncheckedConnectionError(e);
            }
        }

        private void addTrailingHeaders(HeadersFrame headersFrame) {
            responseInfo.add(headersFrame);
        }
    }
}