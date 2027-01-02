/*
 * Copyright © 2023, 2024, 2025, 2026, 2027 Peter Doornbosch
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

import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.generic.InvalidIntegerEncodingException;
import tech.kwik.core.generic.VariableLengthInteger;
import tech.kwik.flupke.Http3Connection;
import tech.kwik.flupke.HttpStream;
import tech.kwik.qpack.Decoder;
import tech.kwik.qpack.Encoder;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.ProtocolException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static tech.kwik.flupke.impl.SettingsFrame.*;

public class Http3ConnectionImpl implements Http3Connection {

    // https://www.rfc-editor.org/rfc/rfc9114.html#name-stream-types
    public static final int STREAM_TYPE_CONTROL_STREAM = 0x00;
    public static final int STREAM_TYPE_PUSH_STREAM = 0x01;

    // https://www.rfc-editor.org/rfc/rfc9204.html#name-stream-type-registration
    public static final int STREAM_TYPE_QPACK_ENCODER = 0x02;
    public static final int STREAM_TYPE_QPACK_DECODER = 0x03;

    // https://www.rfc-editor.org/rfc/rfc9114.html#name-http-3-error-codes
    // "No error. This is used when the connection or stream needs to be closed, but there is no error to signal.
    public static final int H3_NO_ERROR = 0x0100;
    // "Peer violated protocol requirements in a way that does not match a more specific error code or endpoint declines
    //  to use the more specific error code."
    public static final int H3_GENERAL_PROTOCOL_ERROR = 0x0101;
    // "An internal error has occurred in the HTTP stack."
    public static final int H3_INTERNAL_ERROR = 0x0102;
    // "The endpoint detected that its peer created a stream that it will not accept."
    public static final int H3_STREAM_CREATION_ERROR = 0x0103;
    // A stream required by the HTTP/3 connection was closed or reset.
    public static final int H3_CLOSED_CRITICAL_STREAM = 0x0104;
    // A frame was received that was not permitted in the current state or on the current stream.
    public static final int H3_FRAME_UNEXPECTED = 0x0105;
    // A frame that fails to satisfy layout requirements or with an invalid size was received.
    public static final int H3_FRAME_ERROR = 0x0106;
    // The endpoint detected that its peer is exhibiting a behavior that might be generating excessive load.
    public static final int H3_EXCESSIVE_LOAD = 0x0107;
    // A stream ID or push ID was used incorrectly, such as exceeding a limit, reducing a limit, or being reused.
    public static final int H3_ID_ERROR = 0x0108;
    // An endpoint detected an error in the payload of a SETTINGS frame.
    public static final int H3_SETTINGS_ERROR = 0x0109;
    // No SETTINGS frame was received at the beginning of the control stream.
    public static final int H3_MISSING_SETTINGS = 0x010a;
    // A server rejected a request without performing any application processing.
    public static final int H3_REQUEST_REJECTED = 0x010b;
    // The request or its response (including pushed response) is cancelled.
    public static final int H3_REQUEST_CANCELLED = 0x010c;
    // The client's stream terminated without containing a fully formed request.
    public static final int H3_REQUEST_INCOMPLETE = 0x010d;
    // An HTTP message was malformed and cannot be processed.
    public static final int H3_MESSAGE_ERROR = 0x010e;
    // The TCP connection established in response to a CONNECT request was reset or abnormally closed.
    public static final int H3_CONNECT_ERROR = 0x010f;
    // The requested operation cannot be served over HTTP/3. The peer should retry over HTTP/1.1."
    public static final int H3_VERSION_FALLBACK = 0x0110;
    // https://www.rfc-editor.org/rfc/rfc9297#section-5.2
    // "Datagram or Capsule Protocol parse error"
    public static final int H3_DATAGRAM_ERROR = 0x33;
    // https://www.ietf.org/archive/id/draft-ietf-masque-h3-datagram-08.html
    public static final long SETTINGS_ENABLE_DATAGRAM_DEPRECATED = 0xFFD277L;

    // https://www.rfc-editor.org/rfc/rfc9114.html#name-frame-types
    public static final int FRAME_TYPE_DATA = 0x00;
    public static final int FRAME_TYPE_HEADERS = 0x01;
    public static final int FRAME_TYPE_CANCEL_PUSH = 0x03;
    public static final int FRAME_TYPE_SETTINGS = 0x04;
    public static final int FRAME_TYPE_PUSH_PROMISE = 0x05;
    public static final int FRAME_TYPE_GOAWAY = 0x07;
    public static final int FRAME_TYPE_MAX_PUSH_ID = 0x0d;

    // Maximum size of a SETTINGS frame payload a peer may send; RFC 9114 does not define a limit.
    public static final int MAX_SETTINGS_FRAME_SIZE = 5 * 1024;
    // Maximum number and total payload size of frames of unknown type a peer may send before the HEADERS frame on a
    // request stream; RFC 9114 does not define a limit.
    public static final int MAX_UNKNOWN_FRAMES_BEFORE_HEADERS = 64;
    public static final int MAX_UNKNOWN_FRAMES_SIZE_BEFORE_HEADERS = 16 * 1024;

    protected final QuicConnection quicConnection;
    protected InputStream peerEncoderStream;
    protected int peerQpackBlockedStreams;
    protected int peerQpackMaxTableCapacity;
    protected Map<Long, Consumer<HttpStream>> unidirectionalStreamHandler = new HashMap<>();
    protected final Decoder qpackDecoder;
    protected final Map<Long, Long> settingsParameters;
    protected final Map<Long, Long> peerSettingsParameters;
    protected final CountDownLatch settingsFrameReceived;
    private final List<Long> internalSettingsParameterIds = List.of(
            (long) QPACK_MAX_TABLE_CAPACITY,
            (long) QPACK_BLOCKED_STREAMS,
            (long) SETTINGS_ENABLE_CONNECT_PROTOCOL,
            (long) SETTINGS_H3_DATAGRAM,
            (long) SETTINGS_ENABLE_DATAGRAM_DEPRECATED
    );
    protected Encoder qpackEncoder;
    private Map<Long, Consumer<byte[]>> datagramHandlers;
    private volatile BiFunction<Long, byte[], Boolean> defaultDatagramHandler;
    private final boolean datagramEnabled;

    /**
     * @param quicConnection the underlying QUIC connection to use for this HTTP/3 connection
     * @param datagramEnabled whether HTTP3 datagram extension (RFC 9297) is enabled
     */
    public Http3ConnectionImpl(QuicConnection quicConnection, boolean datagramEnabled) {
        this.quicConnection = quicConnection;
        this.datagramEnabled = datagramEnabled;
        qpackDecoder = Decoder.newBuilder().build();
        settingsParameters = new HashMap<>();
        settingsParameters.put((long) QPACK_MAX_TABLE_CAPACITY, 0L);
        settingsParameters.put((long) QPACK_BLOCKED_STREAMS, 0L);
        if (datagramEnabled) {
            // https://www.rfc-editor.org/rfc/rfc9297#section-2.1.1
            // "An endpoint can indicate to its peer that it is willing to receive HTTP/3 Datagrams by sending the
            //  SETTINGS_H3_DATAGRAM (0x33) setting with a value of 1."
            settingsParameters.put((long) SETTINGS_H3_DATAGRAM, 1L);
            settingsParameters.put((long) SETTINGS_ENABLE_DATAGRAM_DEPRECATED, 1L);
            datagramHandlers = new ConcurrentHashMap<>();
            quicConnection.setDatagramHandler(this::handleDatagram);
        }

        peerSettingsParameters = new HashMap<>();

        settingsFrameReceived = new CountDownLatch(1);

        registerStandardStreamHandlers();
        qpackEncoder = Encoder.newBuilder().build();
    }

    @Override
    public void registerUnidirectionalStreamType(long streamType, Consumer<HttpStream> handler) {
        // ensure the stream type is not one of the standard types
        if (streamType >= 0x00 && streamType <= 0x03) {
            throw new IllegalArgumentException("Cannot register standard stream type");
        }
        if (isReservedStreamType(streamType)) {
            throw new IllegalArgumentException("Cannot register reserved stream type");
        }
        unidirectionalStreamHandler.put(streamType, handler);
    }

    @Override
    public void registerDatagramHandler(Long streamId, Consumer<byte[]> httpDatagramHandler) {
        if (!datagramEnabled) {
            throw new IllegalStateException("Datagram extension is not enabled on this connection");
        }
        if (streamId < 0 || streamId % 4 != 0) {
            throw new IllegalArgumentException("Stream id must be a non-negative integer and a multiple of 4");
        }
        datagramHandlers.put(streamId, httpDatagramHandler);
    }

    @Override
    public void unregisterDatagramHandler(Long streamId) {
        if (!datagramEnabled) {
            throw new IllegalStateException("Datagram extension is not enabled on this connection");
        }
        datagramHandlers.remove(streamId);
    }

    @Override
    public void registerDefaultDatagramHandler(BiFunction<Long, byte[], Boolean> handler) {
        if (!datagramEnabled) {
            throw new IllegalStateException("Datagram extension is not enabled on this connection");
        }
        defaultDatagramHandler = handler;
    }

    private void handleDatagram(byte[] data) {
        ByteBuffer buffer = ByteBuffer.wrap(data);
        try {
            // https://www.rfc-editor.org/rfc/rfc9297#section-2.1
            // "When used with HTTP/3, the Datagram Data field of QUIC DATAGRAM frames uses the following format:
            //    HTTP/3 Datagram {
            //      Quarter Stream ID (i),
            //      HTTP Datagram Payload (..),
            //    }"
            long quarterStreamId = VariableLengthInteger.parseLong(buffer);
            long streamId = 4 * quarterStreamId;
            byte[] datagramData = new byte[buffer.remaining()];
            buffer.get(datagramData);
            Consumer<byte[]> handler = datagramHandlers.get(streamId);
            if (handler != null) {
                handler.accept(datagramData);
            }
            else if (defaultDatagramHandler != null) {
                defaultDatagramHandler.apply(streamId, datagramData);
            }
        }
        catch (InvalidIntegerEncodingException e) {
            // https://www.rfc-editor.org/rfc/rfc9297#section-2.1
            // "Receipt of a QUIC DATAGRAM frame whose payload is too short to allow parsing the Quarter Stream ID
            //  field MUST be treated as an HTTP/3 connection error of type H3_DATAGRAM_ERROR (0x33)."
            connectionError(H3_DATAGRAM_ERROR);
        }
    }

    @Override
    public HttpStream createUnidirectionalStream(long streamType) throws IOException {
        // ensure the stream type is not one of the standard types
        if (streamType >= 0x00 && streamType <= 0x03) {
            throw new IllegalArgumentException("Cannot create standard stream type");
        }
        if (isReservedStreamType(streamType)) {
            throw new IllegalArgumentException("Cannot create reserved stream type");
        }
        QuicStream quicStream = quicConnection.createStream(false);
        VariableLengthIntegerUtil.write(streamType, quicStream.getOutputStream());
        return new HttpStream() {
            @Override
            public OutputStream getOutputStream() {
                return quicStream.getOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                throw new IllegalStateException("Cannot read from unidirectional stream");
            }

            @Override
            public long getStreamId() {
                return quicStream.getStreamId();
            }

            @Override
            public boolean isBidirectional() {
                return false;
            }

            @Override
            public void abortReading(long errorCode) {
                quicStream.abortReading(errorCode);
            }

            @Override
            public void resetStream(long errorCode) {
                quicStream.resetStream(errorCode);
            }

            @Override
            public void resetStreamAt(long errorCode, long reliableSize) {
                quicStream.resetStreamAt(errorCode, reliableSize);
            }
        };
    }

    @Override
    public HttpStream createBidirectionalStream() throws IOException {
        return wrap(quicConnection.createStream(true));
    }

    @Override
    public void sendDatagram(long streamId, byte[] data) {
        if (!datagramEnabled) {
            throw new IllegalStateException("Datagram extension is not enabled on this connection");
        }
        if (streamId < 0 || streamId % 4 != 0) {
            throw new IllegalArgumentException("Stream id must be a non-negative integer and a multiple of 4");
        }
        // https://www.rfc-editor.org/rfc/rfc9297#section-2.1
        // "When used with HTTP/3, the Datagram Data field of QUIC DATAGRAM frames uses the following format:
        //    HTTP/3 Datagram {
        //      Quarter Stream ID (i),
        //      HTTP Datagram Payload (..),
        //    }"
        long quarterStreamId = streamId / 4;
        ByteBuffer buffer = ByteBuffer.allocate(VariableLengthInteger.bytesNeeded(quarterStreamId) + data.length);
        VariableLengthInteger.encode(quarterStreamId, buffer);
        buffer.put(data);
        quicConnection.sendDatagram(buffer.array());
    }

    @Override
    public void addSettingsParameter(long identifier, long value) {
        if (identifier < 0) {
            throw new IllegalArgumentException("Identifier must be a positive integer");
        }
        if (internalSettingsParameterIds.contains(identifier)) {
            throw new IllegalArgumentException("Cannot overwrite internal settings parameter");
        }
        settingsParameters.put(identifier, value);
    }

    @Override
    public Optional<Long> getPeerSettingsParameter(long identifier) {
        try {
            settingsFrameReceived.await(10, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            return Optional.empty();
        }
        return Optional.ofNullable(peerSettingsParameters.get(identifier));
    }

    @Override
    public boolean canUseReliableStreamReset() {
        return quicConnection.canUseReliableStreamReset();
    }

    private boolean isReservedStreamType(long streamType) {
        // https://www.rfc-editor.org/rfc/rfc9114.html#stream-grease
        // Stream types of the format 0x1f * N + 0x21 for non-negative integer values of N are reserved
        return (streamType - 0x21) % 0x1f == 0;
    }

    protected void registerStandardStreamHandlers() {
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-unidirectional-streams
        // "Two stream types are defined in this document: control streams (Section 6.2.1) and push streams (Section 6.2.2).
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-control-streams
        // "A control stream is indicated by a stream type of 0x00."
        unidirectionalStreamHandler.put((long) STREAM_TYPE_CONTROL_STREAM, httpStream -> processControlStream(httpStream.getInputStream()));
        // "[QPACK] defines two additional stream types. Other stream types can be defined by extensions to HTTP/3;..."
        // https://www.rfc-editor.org/rfc/rfc9204.html#name-encoder-and-decoder-streams
        // "An encoder stream is a unidirectional stream of type 0x02."
        unidirectionalStreamHandler.put((long) STREAM_TYPE_QPACK_ENCODER, httpStream -> setPeerEncoderStream(httpStream.getInputStream()));

        unidirectionalStreamHandler.put((long) STREAM_TYPE_QPACK_DECODER, httpStream -> {});
    }

    protected void handleUnidirectionalStream(QuicStream quicStream) {
        InputStream stream = quicStream.getInputStream();
        long streamType;
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-unidirectional-streams
        // "Unidirectional streams, in either direction, are used for a range of purposes. The purpose is indicated by
        //  a stream type, which is sent as a variable-length integer at the start of the stream."
        try {
            streamType = VariableLengthInteger.parseLong(stream);
        }
        catch (IOException ioError) {
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-unidirectional-streams
            // "A receiver MUST tolerate unidirectional streams being closed or reset prior to the reception of the
            //  unidirectional stream header."
            return;
        }
        Consumer<HttpStream> streamHandler = unidirectionalStreamHandler.get(streamType);
        if (streamHandler != null) {
            streamHandler.accept(wrap(quicStream));
        }
        else {
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-unidirectional-streams
            // "If the stream header indicates a stream type that is not supported by the recipient, the remainder
            //  of the stream cannot be consumed as the semantics are unknown. Recipients of unknown stream types MUST
            //  either abort reading of the stream or discard incoming data without further processing. If reading is
            //  aborted, the recipient SHOULD use the H3_STREAM_CREATION_ERROR error code "
            quicStream.abortReading(H3_STREAM_CREATION_ERROR);
        }
    }

    protected HttpStream wrap(QuicStream quicStream) {
        return wrapWith(quicStream, quicStream.getInputStream());
    }

    protected HttpStream wrapWith(QuicStream quicStream, InputStream inputStream) {
        return new HttpStream() {
            @Override
            public OutputStream getOutputStream() {
                return quicStream.getOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                return inputStream;
            }

            @Override
            public long getStreamId() {
                return quicStream.getStreamId();
            }

            @Override
            public boolean isBidirectional() {
                return quicStream.isBidirectional();
            }

            @Override
            public void abortReading(long errorCode) {
                quicStream.abortReading(errorCode);
            }

            @Override
            public void resetStream(long errorCode) {
                quicStream.resetStream(errorCode);
            }

            @Override
            public void resetStreamAt(long errorCode, long reliableSize) {
                quicStream.resetStreamAt(errorCode, reliableSize);
            }
        };
    }

    protected void startControlStream() {
        try {
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-control-streams
            // "Each side MUST initiate a single control stream at the beginning of the connection and send its SETTINGS
            //  frame as the first frame on this stream."
            QuicStream clientControlStream = quicConnection.createStream(false);
            OutputStream clientControlOutput = clientControlStream.getOutputStream();
            clientControlOutput.write(STREAM_TYPE_CONTROL_STREAM);

            SettingsFrame settingsFrame = new SettingsFrame();
            settingsFrame.addParameters(settingsParameters);
            ByteBuffer serializedSettings = settingsFrame.getBytes();
            clientControlStream.getOutputStream().write(serializedSettings.array(), 0, serializedSettings.limit());
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-control-streams
            // "The sender MUST NOT close the control stream, and the receiver MUST NOT request that the sender close
            //  the control stream."
        }
        catch (IOException e) {
            // QuicStream's output stream will never throw an IOException, unless stream is closed.
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-control-streams
            // "If either control stream is closed at any point, this MUST be treated as a connection error of type
            //  H3_CLOSED_CRITICAL_STREAM."
            connectionError(H3_CLOSED_CRITICAL_STREAM);
        }
    }

    protected void processControlStream(InputStream controlStream) {
        try {
            // https://www.rfc-editor.org/rfc/rfc9114.html#name-control-streams
            // "Each side MUST initiate a single control stream at the beginning of the connection and send its SETTINGS
            //  frame as the first frame on this stream."
            long frameType = VariableLengthInteger.parseLong(controlStream);
            // "If the first frame of the control stream is any other frame type, this MUST be treated as a connection error
            //  of type H3_MISSING_SETTINGS."
            if (frameType != (long) FRAME_TYPE_SETTINGS) {
                connectionError(H3_MISSING_SETTINGS);
            }
            long frameLength = VariableLengthInteger.parseLong(controlStream);
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-10.5
            // "Implementations SHOULD track the use of these features and set limits on their use. An endpoint MAY treat
            //  activity that is suspicious as a connection error of type H3_EXCESSIVE_LOAD"
            if (frameLength > MAX_SETTINGS_FRAME_SIZE) {
                connectionError(H3_EXCESSIVE_LOAD);
                return;
            }
            byte[] payload = readExact(controlStream, (int) frameLength);

            SettingsFrame settingsFrame = new SettingsFrame().parsePayload(ByteBuffer.wrap(payload));
            peerQpackMaxTableCapacity = settingsFrame.getQpackMaxTableCapacity();
            peerQpackBlockedStreams = settingsFrame.getQpackBlockedStreams();
            peerSettingsParameters.putAll(settingsFrame.getAllParameters());
            settingsFrameReceived.countDown();
        }
        catch (IOException e) {
            // "If either control stream is closed at any point, this MUST be treated as a connection error of type
            //  H3_CLOSED_CRITICAL_STREAM."
            connectionError(H3_CLOSED_CRITICAL_STREAM);
        }
    }

    void setPeerEncoderStream(InputStream stream) {
        peerEncoderStream = stream;
    }

    protected void connectionError(long http3ErrorCode) {
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-error-handling
        // "If an entire connection needs to be terminated, QUIC similarly provides mechanisms to communicate a reason;
        //  see Section 5.3 of [QUIC-TRANSPORT]. This is referred to as a "connection error". Similar to stream errors,
        //  an HTTP/3 implementation can terminate a QUIC connection and communicate the reason using an error code
        //  from Section 8.1."
        quicConnection.close(http3ErrorCode, null);
    }

    protected void streamError(long http3ErrorCode, QuicStream quicStream) {
        // https://www.rfc-editor.org/rfc/rfc9114.html#name-error-handling
        // "When a stream cannot be completed successfully, QUIC allows the application to abruptly terminate (reset)
        //  that stream and communicate a reason; see Section 2.4 of [QUIC-TRANSPORT]. This is referred to as a
        //  "stream error". An HTTP/3 implementation can decide to close a QUIC stream and communicate the type of error."
        quicStream.resetStream(http3ErrorCode);
    }

    protected byte[] readExact(InputStream inputStream, int length) throws IOException {
        byte[] data = inputStream.readNBytes(length);
        if (data.length != length) {
            throw new EOFException("Stream closed by peer");
        }
        return data;
    }

    /**
     * Skips exactly the given number of bytes.
     * @throws EOFException  when the stream ends before the given number of bytes is skipped
     */
    protected static void skipExact(InputStream inputStream, long length) throws IOException {
        long remaining = length;
        while (remaining > 0) {
            long skipped = inputStream.skip(remaining);
            if (skipped <= 0) {
                if (inputStream.read() == -1) {
                    throw new EOFException("Stream closed by peer");
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    protected void handleIncomingStream(QuicStream quicStream) {
        if (quicStream.isUnidirectional()) {
            handleUnidirectionalStream(quicStream);
        } else {
            handleBidirectionalStream(quicStream);
        }
    }

    protected void handleBidirectionalStream(QuicStream quicStream) {}

    protected static boolean unknownFrameType(Long frameType) {
        assert frameType != null && frameType >= 0;
        return frameType != FRAME_TYPE_DATA &&
                frameType != FRAME_TYPE_HEADERS &&
                frameType != FRAME_TYPE_CANCEL_PUSH &&
                frameType != FRAME_TYPE_SETTINGS &&
                frameType != FRAME_TYPE_PUSH_PROMISE &&
                frameType != FRAME_TYPE_GOAWAY &&
                frameType != FRAME_TYPE_MAX_PUSH_ID;
    }

    protected static boolean isReservedHttp2FrameType(long frameType) {
        // https://www.rfc-editor.org/rfc/rfc9114.html#section-7.2.8
        // "Frame types that were used in HTTP/2 where there is no corresponding HTTP/3 frame have also been reserved
        //  (Section 11.2.1). These frame types MUST NOT be sent, and their receipt MUST be treated as a connection
        //  error of type H3_FRAME_UNEXPECTED."
        return frameType == 0x02 || frameType == 0x06 || frameType == 0x08 || frameType == 0x09;
    }

    /**
     * Skips the frames of unknown type that precede the HEADERS frame on a request stream.
     * @param inputStream  pushback buffer must be at least 8 bytes!
     * @return the type of the first frame that is not skipped; that frame is left unread on the stream
     * @throws ConnectionError  with H3_FRAME_UNEXPECTED when a frame type reserved because it was used in HTTP/2 is
     * encountered, or with H3_EXCESSIVE_LOAD when the number or total size of the skipped frames exceeds the limits
     */
    protected long skipUnknownFramesBeforeHeaders(PushbackInputStream inputStream) throws IOException, ConnectionError {
        // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.1
        // "Frames of unknown types (Section 9), including reserved frames (Section 7.2.8) MAY be sent on a request or
        //  push stream before, after, or interleaved with other frames described in this section."
        // https://www.rfc-editor.org/rfc/rfc9114.html#section-9
        // "Implementations MUST ignore unknown or unsupported values in all extensible protocol elements."
        int framesSkipped = 0;
        long bytesSkipped = 0;
        long frameType = VariableLengthIntegerUtil.peekLong(inputStream);
        while (unknownFrameType(frameType)) {
            if (isReservedHttp2FrameType(frameType)) {
                throw new ConnectionError(H3_FRAME_UNEXPECTED);
            }
            VariableLengthInteger.parseLong(inputStream);  // Consume the (peeked) frame type
            long frameLength = VariableLengthInteger.parseLong(inputStream);
            framesSkipped++;
            bytesSkipped += frameLength;
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-10.5
            // "Implementations SHOULD track the use of these features and set limits on their use. An endpoint MAY treat
            //  activity that is suspicious as a connection error of type H3_EXCESSIVE_LOAD"
            if (framesSkipped > MAX_UNKNOWN_FRAMES_BEFORE_HEADERS || bytesSkipped > MAX_UNKNOWN_FRAMES_SIZE_BEFORE_HEADERS) {
                throw new ConnectionError(H3_EXCESSIVE_LOAD);
            }
            skipExact(inputStream, frameLength);
            frameType = VariableLengthIntegerUtil.peekLong(inputStream);
        }
        return frameType;
    }

    /**
     * Implementation of HttpStream that sends and receives data encapsulated in HTTP3 (data) frames.
     */
    public class HttpStreamImpl implements HttpStream {

        private final QuicStream quicStream;
        private final OutputStream outputStream;
        private final InputStream inputStream;

        public HttpStreamImpl(QuicStream quicStream) {
            this.quicStream = quicStream;

            outputStream = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    new DataFrame(new byte[] { (byte) b }).writeTo(quicStream.getOutputStream());
                }

                @Override
                public void write(byte[] b) throws IOException {
                    new DataFrame(b).writeTo(quicStream.getOutputStream());
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    ByteBuffer data = ByteBuffer.wrap(b, off, len);
                    new DataFrame(data).writeTo(quicStream.getOutputStream());
                }

                @Override
                public void flush() throws IOException {
                    quicStream.getOutputStream().flush();
                }

                @Override
                public void close() throws IOException {
                    quicStream.getOutputStream().close();
                }
            };

            inputStream = new InputStream() {
                private PushbackInputStream sourceInputStream = new PushbackInputStream(quicStream.getInputStream(), 1);
                private long dataFrameBytesRemaining = 0;
                private boolean atEndOfStream = false;

                @Override
                public int available() throws IOException {
                    if (checkData()) {
                        return dataFrameBytesRemaining < Integer.MAX_VALUE ? (int) dataFrameBytesRemaining : Integer.MAX_VALUE;
                    }
                    else {
                        return 0;
                    }
                }

                @Override
                public int read() throws IOException {
                    if (checkData()) {
                        dataFrameBytesRemaining--;
                        return sourceInputStream.read();
                    }
                    else {
                        return -1;
                    }
                }

                @Override
                public int read(byte[] b) throws IOException {
                    if (checkData()) {
                        int canRead = dataFrameBytesRemaining > Integer.MAX_VALUE? b.length: Integer.min((int) dataFrameBytesRemaining, b.length);
                        assert canRead > 0;
                        int read = sourceInputStream.read(b, 0, canRead);
                        dataFrameBytesRemaining -= read;
                        return read;
                    }
                    else {
                        return -1;
                    }
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (len <= 0) {
                        return 0;
                    }

                    if (checkData()) {
                        int canRead = dataFrameBytesRemaining > Integer.MAX_VALUE? len: Integer.min((int) dataFrameBytesRemaining, len);
                        assert canRead > 0 && canRead <= len;
                        int read = sourceInputStream.read(b, off, canRead);
                        dataFrameBytesRemaining -= read;
                        return read;
                    }
                    else {
                        return -1;
                    }
                }

                private boolean checkData() throws IOException {
                    if (dataFrameBytesRemaining == 0 && !atEndOfStream) {
                        advanceToNextNonEmptyDataFrame();
                    }
                    return dataFrameBytesRemaining > 0;
                }

                private void advanceToNextNonEmptyDataFrame() throws IOException {
                    assert dataFrameBytesRemaining == 0;
                    // Don't use recursion (which would be simpler), as a (malicious) peer can send an arbitrary number of empty or non-data frames.
                    long frameType;
                    long frameLength;
                    do {
                        int firstByte = sourceInputStream.read();
                        if (firstByte == -1) {
                            atEndOfStream = true;
                            return;
                        }
                        sourceInputStream.unread(firstByte);
                        try {
                            frameType = VariableLengthInteger.parseLong(sourceInputStream);
                            frameLength = VariableLengthInteger.parseLong(sourceInputStream);
                            if (frameType != FRAME_TYPE_DATA) {
                                if (! unknownFrameType(frameType) || isReservedHttp2FrameType(frameType)) {
                                    // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.4
                                    // "Once the CONNECT method has completed, only DATA frames are permitted to be sent on
                                    //  the stream. Extension frames MAY be used if specifically permitted by the definition
                                    //  of the extension. Receipt of any other known frame type MUST be treated as a
                                    //  connection error of type H3_FRAME_UNEXPECTED."
                                    // https://www.rfc-editor.org/rfc/rfc9297#section-3.2
                                    // "Therefore, once both endpoints agree to use the Capsule Protocol, the frame usage
                                    //  requirements of the stream change as specified in Section 8.5 of [HTTP/2] and
                                    //  Section 4.4 of [HTTP/3]."
                                    connectionError(H3_FRAME_UNEXPECTED);
                                    throw new ProtocolException("H3 connection error: " + H3_FRAME_UNEXPECTED);
                                }
                                skipExact(sourceInputStream, frameLength);
                            }
                        }
                        catch (EOFException e) {
                            // https://www.rfc-editor.org/rfc/rfc9114.html#section-7.1
                            // "When a stream terminates cleanly, if the last frame on the stream was truncated, this
                            //  MUST be treated as a connection error of type H3_FRAME_ERROR."
                            connectionError(H3_FRAME_ERROR);
                            throw new ProtocolException("H3 connection error: " + H3_FRAME_ERROR);
                        }
                    }
                    while (frameType != FRAME_TYPE_DATA || frameLength == 0);
                    dataFrameBytesRemaining = frameLength;
                }
            };
        }

        public OutputStream getOutputStream() {
            return outputStream;
        }

        public InputStream getInputStream() {
            return inputStream;
        }

        @Override
        public long getStreamId() {
            return quicStream.getStreamId();
        }

        @Override
        public boolean isBidirectional() {
            return quicStream.isBidirectional();
        }

        @Override
        public void abortReading(long errorCode) {
            quicStream.abortReading(errorCode);
        }

        @Override
        public void resetStream(long errorCode) {
            quicStream.resetStream(errorCode);
        }

        @Override
        public void resetStreamAt(long errorCode, long reliableSize) {
            quicStream.resetStreamAt(errorCode, reliableSize);
        }
    }
}
