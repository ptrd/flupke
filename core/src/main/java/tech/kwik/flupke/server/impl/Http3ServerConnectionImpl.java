/*
 * Copyright © 2021, 2022, 2023, 2024, 2025, 2026, 2027 Peter Doornbosch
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
package tech.kwik.flupke.server.impl;

import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.generic.VariableLengthInteger;
import tech.kwik.core.server.ApplicationProtocolConnection;
import tech.kwik.core.server.ServerConnection;
import tech.kwik.flupke.HttpError;
import tech.kwik.flupke.HttpStream;
import tech.kwik.flupke.impl.*;
import tech.kwik.flupke.server.*;
import tech.kwik.qpack.Encoder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static tech.kwik.flupke.impl.SettingsFrame.SETTINGS_ENABLE_CONNECT_PROTOCOL;


/**
 * Http connection serving HTTP requests using a given HttpRequestHandler.
 */
public class Http3ServerConnectionImpl extends Http3ConnectionImpl implements Http3ServerConnection, ApplicationProtocolConnection {

    public static int DEFAULT_MAX_HEADER_SIZE = 10 * 1024;
    public static int DEFAULT_MAX_DATA_SIZE = 10 * 1024 * 1024;

    private final HttpRequestHandler requestHandler;
    private final InetSocketAddress clientAddress;
    private final long maxHeaderSize;
    private final long maxDataSize;
    private final ExecutorService executor;
    private final Encoder encoder;
    private final Map<String, Http3ServerExtensionFactory> extensionFactories;
    private final Map<String, Http3ServerExtension> instantiatedExtensions;
    private final ReentrantLock extensionInstantiationLock;
    private Map<Long, Consumer<HttpStream>> bidirectionalStreamHandler = new ConcurrentHashMap<>();

    public Http3ServerConnectionImpl(QuicConnection quicConnection, HttpRequestHandler requestHandler, boolean datagramEnabled, ExecutorService executorService, Map<String, Http3ServerExtensionFactory> extensions) {
        this(quicConnection, requestHandler, DEFAULT_MAX_HEADER_SIZE, DEFAULT_MAX_DATA_SIZE, datagramEnabled, executorService, extensions);
    }

    public Http3ServerConnectionImpl(QuicConnection quicConnection, HttpRequestHandler requestHandler, long maxHeaderSize, long maxDataSize, boolean datagramEnabled, ExecutorService executorService, Map<String, Http3ServerExtensionFactory> extensions) {
        super(quicConnection, datagramEnabled);
        this.requestHandler = requestHandler;
        this.maxHeaderSize = maxHeaderSize;
        this.maxDataSize = maxDataSize;
        this.executor = executorService;
        this.extensionFactories = extensions;
        this.instantiatedExtensions = new ConcurrentHashMap<>();
        encoder = Encoder.newBuilder().build();
        clientAddress = ((ServerConnection) quicConnection).getInitialRemoteAddress();
        settingsParameters.put((long) SETTINGS_ENABLE_CONNECT_PROTOCOL, 1L);
        extensionFactories.values().forEach(factory -> {
            factory.getExtensionSettings().forEach((key, value) -> {
                settingsParameters.put(key, value);
            });
        });
        startControlStream();
        extensionInstantiationLock = new ReentrantLock();
    }

    @Override
    public void acceptPeerInitiatedStream(QuicStream quicStream) {
        executor.execute(() -> {
            try {
                handleIncomingStream(quicStream);
            }
            catch (Exception e) {
                try {
                    quicStream.abortReading(H3_INTERNAL_ERROR);
                    quicStream.resetStream(H3_INTERNAL_ERROR);
                }
                catch (Exception e2) {
                }
            }
        });
    }

    @Override
    public void registerBidirectionalStreamHandler(long frameType, Consumer<HttpStream> streamHandler) {
        bidirectionalStreamHandler.put(frameType, streamHandler);
    }

    @Override
    protected void handleBidirectionalStream(QuicStream quicStream) {
        try {
            PushbackInputStream requestStream = new PushbackInputStream(quicStream.getInputStream(), 8);
            long frameType = VariableLengthIntegerUtil.peekLong(requestStream);
            if (bidirectionalStreamHandler.containsKey(frameType)) {
                bidirectionalStreamHandler.get(frameType).accept(wrapWith(quicStream, requestStream));
            }
            else {
                handleStandardRequestResponseStream(replaceInputBy(quicStream, requestStream));
            }
        }
        catch (IOException e) {
            quicStream.abortReading(H3_INTERNAL_ERROR);
            sendHttpErrorResponse(500, "", quicStream);
        }
    }

    protected void handleStandardRequestResponseStream(QuicStream quicStream) {
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-bidirectional-streams
        // "All client-initiated bidirectional streams are used for HTTP requests and responses."
        try {
            HeadersFrame headersFrame = readRequestHeadersFrame(quicStream.getInputStream(), maxHeaderSize);
            handleHttpRequest(headersFrame, quicStream, encoder);
        }
        catch (IOException ioError) {
            quicStream.abortReading(H3_INTERNAL_ERROR);
            sendHttpErrorResponse(500, "", quicStream);
        }
        catch (HttpError httpError) {
            quicStream.abortReading(H3_REQUEST_REJECTED);
            sendHttpErrorResponse(httpError.getStatusCode(), httpError.getMessage(), quicStream);
        }
        catch (StreamError e) {
            streamError(e.getHttp3ErrorCode(), quicStream);
        }
        catch (ConnectionError e) {
            connectionError(e.getHttp3ErrorCode());
        }
    }

    private void handleExtendedConnectMethod(QuicStream quicStream, HeadersFrame headersFrame) throws StreamError {
        String extensionType = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_PROTOCOL);
        Http3ServerExtension http3ServerExtension = getHttp3ServerExtension(extensionType);

        if (http3ServerExtension != null) {
            String authority = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_AUTHORITY);
            String path = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_PATH);
            // https://www.rfc-editor.org/rfc/rfc8441#section-4
            // "On requests that contain the :protocol pseudo-header field, the :scheme and :path pseudo-header fields of
            //  the target URI MUST also be included."
            if (path == null || !isValidPathFor(path, "CONNECT")) {
                throw new StreamError(H3_MESSAGE_ERROR);
            }

            AtomicInteger returnedStatusCode = new AtomicInteger();
            BiConsumer<Integer, Map<String, List<String>>> statusCallback = (statusCode, headers) -> {
                returnedStatusCode.set(statusCode);
                sendHttpStatus(statusCode, headers, null, quicStream, statusCode != 200);
            };
            HttpStream streamWrapper = new HttpStreamImpl(quicStream) {
                @Override
                public OutputStream getOutputStream() {
                    if (returnedStatusCode.get() != 200) {
                        // If the status code is not 200, we should not write to the output stream
                        throw new IllegalStateException("Cannot get output stream when status code is not 200");
                    }
                    return super.getOutputStream();
                }
            };
            http3ServerExtension.handleExtendedConnect(headersFrame.headers(), extensionType, authority, path, statusCallback, streamWrapper);
        }
        else {
            // https://www.rfc-editor.org/rfc/rfc9220.html#name-websockets-upgrade-over-htt
            // "If a server advertises support for Extended CONNECT but receives an Extended CONNECT request with a
            //  ":protocol" value that is unknown or is not supported, the server SHOULD respond to the request with a 501
            //  (Not Implemented) status code"
            sendHttpErrorResponse(501, "", quicStream);
        }
    }

    private Http3ServerExtension getHttp3ServerExtension(String extensionType) {
        extensionInstantiationLock.lock();
        try {
            if (instantiatedExtensions.get(extensionType) != null) {
                return instantiatedExtensions.get(extensionType);
            }

            if (extensionFactories.get(extensionType) != null) {
                Http3ServerExtension http3ServerExtension = extensionFactories.get(extensionType).createExtension(this);
                instantiatedExtensions.put(extensionType, http3ServerExtension);
                return http3ServerExtension;
            }
            else {
                return null;
            }
        }
        finally {
            extensionInstantiationLock.unlock();
        }
    }

    HeadersFrame readRequestHeadersFrame(InputStream requestStream, long maxHeadersSize) throws IOException, HttpError, ConnectionError, StreamError {
        // PushbackInputStream only buffers the unread bytes, so it's safe to use it as a temporary wrapper for the
        // input stream (as long as all unread bytes are re-read before returning from this method).
        PushbackInputStream inputStream = new PushbackInputStream(requestStream, 8);
        skipUnknownFramesBeforeHeaders(inputStream);
        long frameType = VariableLengthInteger.parseLong(inputStream);
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-expressing-http-semantics-i
        // "An HTTP message (request or response) consists of:
        //  the header section, including message control data, sent as a single HEADERS frame, (...)"
        // "Receipt of an invalid sequence of frames MUST be treated as a connection error of type H3_FRAME_UNEXPECTED."
        if (frameType != FRAME_TYPE_HEADERS) {
            throw new ConnectionError(H3_FRAME_UNEXPECTED);
        }
        int payloadLength = VariableLengthInteger.parse(inputStream);
        if (payloadLength > maxHeadersSize) {
            throw new HttpError("max header size exceeded", 431);
        }
        HeadersFrame headersFrame;
        try {
            headersFrame = new HeadersFrame().parsePayload(readExact(inputStream, payloadLength), qpackDecoder, maxHeadersSize);
        }
        catch (MaxHeaderSizeExceededException tooLarge) {
            throw new HttpError("max header size exceeded", 431);
        }
        String method = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_METHOD);
        String scheme = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_SCHEME);
        String path = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_PATH);
        if (method == null ||
                (!method.equals("CONNECT") &&
                        (scheme == null || path == null || !hasValidAuthorityHeader(headersFrame) || !isValidPathFor(path, method))) ||
                (method.equals("CONNECT") &&
                        headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_AUTHORITY) == null)) {
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-request-pseudo-header-field
            // "All HTTP/3 requests MUST include exactly one value for the :method, :scheme, and :path pseudo-header \
            //  fields, unless the request is a CONNECT request; see Section 4.4."
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-request-pseudo-header-field
            // "An HTTP request that omits mandatory pseudo-header fields or contains invalid values for those
            //  pseudo-header fields is malformed."
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-malformed-requests-and-resp
            // "Malformed requests or responses that are detected MUST be treated as a stream error of type H3_MESSAGE_ERROR."
            throw new StreamError(H3_MESSAGE_ERROR);
        }
        return headersFrame;
    }

    private boolean hasValidAuthorityHeader(HeadersFrame headersFrame) {
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-request-pseudo-header-field
        // "If the :scheme pseudo-header field identifies a scheme that has a mandatory authority component
        //  (including "http" and "https"), the request MUST contain either an :authority pseudo-header field or a
        //  Host header field."
        String scheme = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_SCHEME);
        if (scheme.equals("http") || scheme.equals("https")) {
            String authority = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_AUTHORITY);
            if (authority == null) {
                authority = headersFrame.headers().firstValue("host").orElse(null);
            }
            return authority != null && !authority.isBlank();
        }
        else {
            return true;
        }
    }

    /**
     * Checks whether the given value is a valid value for the :path pseudo-header.
     * https://www.rfc-editor.org/rfc/rfc9114.html#name-request-pseudo-header-field
     * ":path: Contains the path and query parts of the target URI (the "path-absolute" production and optionally a ?
     * character followed by the "query" production; see Sections 3.3 and 3.4 of [URI]."
     * "OPTIONS requests that do not include a path component for these URI schemes MUST include a value of * (ASCII 0x2a)"
     *
     * @param path   the value of the :path pseudo-header
     * @param method the request method
     * @return true if the path is valid for the given method
     */
    static boolean isValidPathFor(String path, String method) {
        if (path.equals("*")) {
            return method.equals("OPTIONS");
        }
        try {
            // The URI parser rejects illegal characters and malformed escape sequences.
            URI uri = new URI(path);
            String rawPath = uri.getRawPath();
            String rawPathAndQuery = uri.getRawQuery() != null ? rawPath + "?" + uri.getRawQuery() : rawPath;
            // https://www.rfc-editor.org/rfc/rfc3986#section-3.3
            // path-absolute = "/" [ segment-nz *( "/" segment ) ]
            return rawPath != null && rawPath.startsWith("/")
                    // When the value consists of exactly the path and query, it contains no scheme, authority or
                    // fragment (also rejects values like "///x", that java.net.URI parses as an empty authority).
                    && rawPathAndQuery.equals(path)
                    // java.net.URI allows non-ASCII characters, RFC 3986 does not.
                    && uri.toASCIIString().equals(path);
        }
        catch (URISyntaxException e) {
            return false;
        }
    }

    private void sendHttpErrorResponse(int statusCode, String message, HttpServerResponse response) {
        response.setStatus(statusCode);
        try {
            response.getOutputStream().close();
        }
        catch (IOException e) {
        }
    }

    private void sendHttpErrorResponse(int statusCode, String message, QuicStream quicStream) {
        sendHttpStatus(statusCode, Map.of(), message, quicStream, true);
    }

    private void sendHttpStatus(int statusCode, Map<String, List<String>> headers, String message, QuicStream quicStream, boolean closeOutput) {
        try {
            OutputStream outputStream = quicStream.getOutputStream();
            HeadersFrame headersFrame = new HeadersFrame(HttpHeaders.of(headers, (a,b) -> true),
                    Map.of(HeadersFrame.PSEUDO_HEADER_STATUS, Integer.toString(statusCode)));
            outputStream.write(headersFrame.toBytes(encoder));
        }
        catch (IOException e) {
        }
        finally {
            if (closeOutput) {
                try {
                    quicStream.getOutputStream().close();
                }
                catch (IOException e) {}
            }
        }
    }

    void handleHttpRequest(HeadersFrame headersFrame, QuicStream quicStream, Encoder qpackEncoder) throws StreamError, ConnectionError {
        String method = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_METHOD);
        String path = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_PATH);
        String auth = headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_AUTHORITY);

        boolean isConnect = "CONNECT".equals(method);
        boolean extendedConnect = isConnect && headersFrame.getPseudoHeader(HeadersFrame.PSEUDO_HEADER_PROTOCOL) != null;
        if (isConnect && !extendedConnect) {
            // https://www.rfc-editor.org/rfc/rfc9110#section-9
            // "An origin server that receives a request method that is unrecognized or not implemented SHOULD respond
            // with the 501 (Not Implemented) status code. "
            sendHttpErrorResponse(501, "", quicStream);
            return;
        }

        DataFramesReader dataFramesReader = new DataFramesReader(quicStream.getInputStream(), maxDataSize);
        HttpServerRequest request = new HttpServerRequestImpl(method, path, auth, headersFrame.headers(), clientAddress, dataFramesReader.getDataFramesStream());
        HttpServerResponseImpl response = new HttpServerResponseImpl(quicStream, qpackEncoder, isConnect);
        try {
            requestHandler.handleRequest(request, response);
            dataFramesReader.checkForConnectionError();
            boolean noStatus = !response.isStatusSet();

            if (extendedConnect && (noStatus || (response.status() >= 200 && response.status() < 300))) {
                handleExtendedConnectMethod(quicStream, headersFrame);
            }
            else {
                dataFramesReader.close();
                if (noStatus) {
                    // no HTTP response status set by request handler => internal server error.
                    response.setStatus(500);
                }

                response.close();
            }
        }
        catch (MaxDataSizeExceededException tooLarge) {
            quicStream.abortReading(H3_REQUEST_REJECTED);
            sendHttpErrorResponse(413, "Payload Too Large", response);
        }
        catch (IOException e) {
            // Ignore, there is nothing we can do. Note Kwik will not throw exception when writing to stream
            // (except when writing to a closed stream)
        }
    }

    /**
     * Wraps the given QuicStream, replacing its input stream by the given input stream (which, to make sense, should
     * be some wrapper around the original input stream of the QuicStream).
     * @param quicStream
     * @param inputStream
     * @return
     */
    private QuicStream replaceInputBy(QuicStream quicStream, InputStream inputStream) {
        return new QuicStream() {

            @Override
            public InputStream getInputStream() {
                return inputStream;
            }

            @Override
            public OutputStream getOutputStream() {
                return quicStream.getOutputStream();
            }

            @Override
            public int getStreamId() {
                return quicStream.getStreamId();
            }

            @Override
            public boolean isUnidirectional() {
                return quicStream.isUnidirectional();
            }

            @Override
            public boolean isClientInitiatedBidirectional() {
                return quicStream.isClientInitiatedBidirectional();
            }

            @Override
            public boolean isServerInitiatedBidirectional() {
                return quicStream.isServerInitiatedBidirectional();
            }

            @Override
            public void abortReading(long applicationProtocolErrorCode) {
                quicStream.abortReading(applicationProtocolErrorCode);
            }

            @Override
            public void resetStream(long applicationProtocolErrorCode) {
                quicStream.resetStream(applicationProtocolErrorCode);
            }
        };
    }
}
