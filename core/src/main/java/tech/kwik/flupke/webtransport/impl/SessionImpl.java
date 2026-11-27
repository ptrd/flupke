/*
 * Copyright © 2023, 2024, 2025, 2026 Peter Doornbosch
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
package tech.kwik.flupke.webtransport.impl;

import tech.kwik.flupke.Http3Connection;
import tech.kwik.flupke.HttpStream;
import tech.kwik.flupke.core.Capsule;
import tech.kwik.flupke.core.CapsuleProtocolStream;
import tech.kwik.flupke.impl.VariableLengthIntegerUtil;
import tech.kwik.flupke.webtransport.Session;
import tech.kwik.flupke.webtransport.WebTransportStream;

import java.io.*;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static tech.kwik.flupke.webtransport.Constants.*;

public class SessionImpl implements Session {

    public static final int MAX_NUMBER_RECEIVED_CAPSULES = 1024;

    private enum State {
        CREATED,
        OPEN,
        CLOSING,
        CLOSED
    }

    private final Http3Connection http3Connection;
    private final WebTransportContext context;
    private final CapsuleProtocolStream connectStream;
    private final long sessionId;
    private final SessionFactory sessionFactory;
    private volatile State state;
    private final ReentrantLock stateChangeLock = new ReentrantLock();
    private final Thread capsuleProcessorThread;
    private Consumer<WebTransportStream> unidirectionalStreamReceiveHandler;
    private Consumer<WebTransportStream> bidirectionalStreamReceiveHandler;
    private BiConsumer<Long, String> sessionTerminatedEventListener;
    private Queue<HttpStream> sendingStreams = new ConcurrentLinkedQueue();
    private Queue<HttpStream> receivingStreams = new ConcurrentLinkedQueue();
    private volatile Consumer<byte[]> datagramHandler;

    SessionImpl(Http3Connection http3Connection, WebTransportContext context, CapsuleProtocolStream connectStream, SessionFactory sessionFactory) {
        this(http3Connection, context, connectStream, s -> {}, s -> {}, sessionFactory);
    }

    SessionImpl(Http3Connection http3Connection, WebTransportContext context, CapsuleProtocolStream connectStream,
                Consumer<WebTransportStream> unidirectionalStreamHandler, Consumer<WebTransportStream> bidirectionalStreamHandler,
                SessionFactory sessionFactory) {
        this.http3Connection = http3Connection;
        this.context = context;
        this.connectStream = connectStream;
        sessionId = connectStream.getStreamId();
        this.sessionFactory = sessionFactory;

        state = State.CREATED;

        unidirectionalStreamReceiveHandler = Optional.ofNullable(unidirectionalStreamHandler).orElse(stream -> {
            System.err.println("No handler set for incoming unidirectional stream.");
        });
        bidirectionalStreamReceiveHandler = Optional.ofNullable(bidirectionalStreamHandler).orElse(stream -> {
            System.err.println("No handler set for incoming bidirectional stream.");
        });
        sessionTerminatedEventListener = (errorCode, errorMessage) -> {};

        connectStream.registerCapsuleParser(CLOSE_WEBTRANSPORT_SESSION, inputStream -> {
            try {
                return new CloseWebtransportSessionCapsule(inputStream);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        capsuleProcessorThread = new Thread(() -> receiveAndProcessCapsules(connectStream), "webtransport-connectstream-" + sessionId);
        capsuleProcessorThread.start();
    }

    @Override
    public void open() {
        changeState(State.OPEN, state -> state == State.CREATED, state -> state == State.OPEN);

        sessionFactory.startSession(this);
    }

    private void receiveAndProcessCapsules(CapsuleProtocolStream connectStream) {
        try {
            int nrOfCapsulesReceived = 0;
            boolean closed = false;
            while (! closed) {
                Capsule receivedCapsule = connectStream.receive();
                if (receivedCapsule.getType() == CLOSE_WEBTRANSPORT_SESSION) {
                    CloseWebtransportSessionCapsule webtransportClose = (CloseWebtransportSessionCapsule) receivedCapsule;
                    closedByPeer(webtransportClose.getApplicationErrorCode(), webtransportClose.getApplicationErrorMessage());
                    closed = true;
                }
                if (nrOfCapsulesReceived++ > MAX_NUMBER_RECEIVED_CAPSULES) {
                    shutdown(0, "Excessive number of capsules received on CONNECT stream");
                }
            }
        }
        catch (IOException e) {
            // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-09.html#name-session-termination
            // "Cleanly terminating a CONNECT stream without a CLOSE_WEBTRANSPORT_SESSION capsule SHALL be
            //  semantically equivalent to terminating it with a CLOSE_WEBTRANSPORT_SESSION capsule that has an error
            //  code of 0 and an empty error string."
            closedByPeer(0, "");
        }
        catch (Exception e) {
            shutdown(0, e.toString());
        }
    }

    @Override
    public WebTransportStream createUnidirectionalStream() throws IOException {
        checkState();

        // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-09.html#name-unidirectional-streams
        // "The HTTP/3 unidirectional stream type SHALL be 0x54. The body of the stream SHALL be the stream type,
        //  followed by the session ID, encoded as a variable-length integer, followed by the user-specified stream data."
        HttpStream httpStream = http3Connection.createUnidirectionalStream(STREAM_TYPE_WEBTRANSPORT);
        VariableLengthIntegerUtil.write(sessionId, httpStream.getOutputStream());
        sendingStreams.add(httpStream);
        return wrap(httpStream);
    }

    @Override
    public WebTransportStream createBidirectionalStream() throws IOException {
        checkState();

        HttpStream httpStream = http3Connection.createBidirectionalStream();
        // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-09.html#name-bidirectional-streams
        // "The signal value, 0x41, is used by clients and servers to open a bidirectional WebTransport stream."
        VariableLengthIntegerUtil.write(FRAME_TYPE_WEBTRANSPORT_STREAM, httpStream.getOutputStream());
        VariableLengthIntegerUtil.write(sessionId, httpStream.getOutputStream());
        sendingStreams.add(httpStream);
        receivingStreams.add(httpStream);
        return wrap(httpStream);
    }

    private void checkState() throws IOException {
        if (state == State.CREATED) {
            throw new IllegalStateException("Session is not opened yet");
        }
        if (state != State.OPEN) {
            throw new IOException("Session is closed");
        }
    }

    public void sendDatagram(byte[] data) throws IOException {
        checkState();
        http3Connection.sendDatagram(sessionId, data);
    }

    @Override
    public void setUnidirectionalStreamReceiveHandler(Consumer<WebTransportStream> handler) {
        unidirectionalStreamReceiveHandler = Objects.requireNonNull(handler);
    }

    @Override
    public void setBidirectionalStreamReceiveHandler(Consumer<WebTransportStream> handler) {
        bidirectionalStreamReceiveHandler = Objects.requireNonNull(handler);
    }

    @Override
    public void setDatagramHandler(Consumer<byte[]> handler) {
        datagramHandler = handler;
        http3Connection.registerDatagramHandler(sessionId, Objects.requireNonNull(handler));
        if (state == State.CLOSING || state == State.CLOSED) {
            // Session was closed concurrently (or before), so the handler must not be retained by the connection.
            unregisterDatagramHandler();
        }
    }

    private void unregisterDatagramHandler() {
        if (datagramHandler != null) {
            http3Connection.unregisterDatagramHandler(sessionId);
        }
    }

    @Override
    public void close(long applicationErrorCode, String applicationErrorMessage) throws IOException {
        if (! changeState(State.CLOSING, state -> state == State.OPEN, state -> state == State.CLOSING || state == State.CLOSED)) {
            return;
        }

        // https://www.ietf.org/archive/id/draft-ietf-webtrans-overview-07.html#name-session-wide-features
        // "Terminate the session while communicating to the peer an unsigned 32-bit error code and an error reason
        //  string of at most 1024 bytes."
        if (applicationErrorCode < 0 || applicationErrorCode > 0xffffffffL) {
            throw new IllegalArgumentException("Application error code must be a 32-bit unsigned integer");
        }
        if (applicationErrorMessage.getBytes().length > 1024) {
            throw new IllegalArgumentException("Error message must not be longer than 1024 bytes");
        }

        CloseWebtransportSessionCapsule capsule = new CloseWebtransportSessionCapsule((int) applicationErrorCode, applicationErrorMessage);
        connectStream.sendAndClose(capsule);
        stopSending();
        resetSenders();
        abortReading();
        stopReceivingCapsules();
        unregisterDatagramHandler();
        sessionTerminatedEventListener.accept(applicationErrorCode, applicationErrorMessage);
        sessionFactory.removeSession(this);
    }

    private void stopReceivingCapsules() {
        capsuleProcessorThread.interrupt();
    }

    @Override
    public void close() throws IOException {
        // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-09.html#name-session-termination
        // "Cleanly terminating a CONNECT stream without a CLOSE_WEBTRANSPORT_SESSION capsule SHALL be semantically
        //  equivalent to terminating it with a CLOSE_WEBTRANSPORT_SESSION capsule that has an error code of 0 and an
        //  empty error string."
        close(0, "");
    }

    @Override
    public void registerSessionTerminatedEventListener(BiConsumer<Long, String> listener) {
        sessionTerminatedEventListener = Objects.requireNonNull(listener);
    }

    void handleDatagram(byte[] data) {
        if (datagramHandler != null) {
            datagramHandler.accept(data);
        }
    }

    void handleStream(HttpStream httpStream) {
        if (httpStream.isUnidirectional()) {
            handleUnidirectionalStream(httpStream);
        }
        else {
            handleBidirectionalStream(httpStream);
        }
    }

    void handleUnidirectionalStream(HttpStream inputStream) {
        if (state == State.OPEN) {
            receivingStreams.add(inputStream);
            unidirectionalStreamReceiveHandler.accept(wrapInputOnly(inputStream));
        }
        else {
            // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-09.html#name-session-termination
            // "Upon learning that the session has been terminated, the endpoint MUST reset the send side and abort
            //  reading on the receive side of all of the streams associated with the session"
            inputStream.abortReading(WEBTRANSPORT_SESSION_GONE);
        }
    }

    void handleBidirectionalStream(HttpStream httpStream) {
        if (state == State.OPEN) {
            sendingStreams.add(httpStream);
            receivingStreams.add(httpStream);
            bidirectionalStreamReceiveHandler.accept(wrap(httpStream));
        }
        else {
            // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-09.html#name-session-termination
            // "Upon learning that the session has been terminated, the endpoint MUST reset the send side and abort
            //  reading on the receive side of all of the streams associated with the session"
            httpStream.abortReading(WEBTRANSPORT_SESSION_GONE);
            httpStream.resetStream(WEBTRANSPORT_SESSION_GONE);
        }
    }

    void closedByPeer(long applicationErrorCode, String applicationErrorMessage) {
        shutdown(applicationErrorCode, applicationErrorMessage);
    }

    private void shutdown(long applicationErrorCode, String applicationErrorMessage) {
        if (! changeState(State.CLOSING, state -> true, state -> state == State.CLOSING || state == State.CLOSED)) {
            return;
        }

        // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-09.html#name-session-termination
        // "Upon learning that the session has been terminated, the endpoint MUST reset the send side and abort reading
        //  on the receive side of all of the streams associated with the session (see Section 2.4 of [RFC9000]) using
        //  the WEBTRANSPORT_SESSION_GONE error code; it MUST NOT send any new datagrams or open any new streams."
        stopSending();
        resetSenders();
        abortReading();
        // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-09.html#name-session-termination
        // "The recipient MUST close the stream upon receiving a FIN. "
        try {
            connectStream.close();
        }
        catch (IOException e) {}

        unregisterDatagramHandler();
        sessionFactory.removeSession(this);
        sessionTerminatedEventListener.accept(applicationErrorCode, applicationErrorMessage);
    }

    private void stopSending() {
        changeState(State.CLOSED);
    }

    private void resetSenders() {
        sendingStreams.forEach(stream -> stream.resetStream(WEBTRANSPORT_SESSION_GONE));
    }

    private void abortReading() {
        receivingStreams.forEach(stream -> stream.abortReading(WEBTRANSPORT_SESSION_GONE));
    }

    private WebTransportStream wrap(HttpStream httpStream) {
        return new WebTransportStream() {
            @Override
            public OutputStream getOutputStream() {
                return wrapSendStream(httpStream);
            }

            @Override
            public InputStream getInputStream() {
                return wrapReceiveStream(httpStream);
            }

            @Override
            public boolean isUnidirectional() {
                return httpStream.isUnidirectional();
            }

            @Override
            public boolean isBidirectional() {
                return httpStream.isBidirectional();
            }

            @Override
            public long getStreamId() {
                return httpStream.getStreamId();
            }
        };
    }

    private WebTransportStream wrapInputOnly(HttpStream inputStream) {
        return new WebTransportStream() {
            @Override
            public OutputStream getOutputStream() {
                return null;
            }

            @Override
            public InputStream getInputStream() {
                return wrapReceiveStream(inputStream);
            }

            @Override
            public boolean isUnidirectional() {
                return inputStream.isUnidirectional();
            }

            @Override
            public boolean isBidirectional() {
                return inputStream.isBidirectional();
            }

            @Override
            public long getStreamId() {
                return inputStream.getStreamId();
            }
        };
    }

    // Wraps the underlying OutputStream so closing it removes the HttpStream
    // from {@link #sendingStreams}. Without this, every stream we create stays
    // referenced for the session's lifetime — even after the user has called
    // close() and Kwik's StreamManager has removed it — because {@code
    // sendingStreams} (used by {@link #resetSenders} on session termination)
    // never shrinks when streams close normally. That retention propagates to
    // the underlying QuicStreamImpl + SendBuffer + RetransmitBuffer instances.
    private OutputStream wrapSendStream(HttpStream httpStream) {
        return new FilterOutputStream(httpStream.getOutputStream()) {
            private boolean removed = false;

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);  // bypass FilterOutputStream's byte-by-byte
            }

            @Override
            public void close() throws IOException {
                try {
                    out.close();
                }
                finally {
                    if (!removed) {
                        removed = true;
                        sendingStreams.remove(httpStream);
                    }
                }
            }
        };
    }

    // Wraps the underlying InputStream so EOF or close() removes the HttpStream
    // from {@link #receivingStreams}. Mirrors {@link #wrapSendStream} for the
    // receive direction so peer-initiated streams (unidirectional or
    // bidirectional) don't pin the underlying QuicStream after the peer FINs.
    private InputStream wrapReceiveStream(HttpStream httpStream) {
        return new FilterInputStream(httpStream.getInputStream()) {
            private boolean removed = false;

            private void onDone() {
                if (!removed) {
                    removed = true;
                    receivingStreams.remove(httpStream);
                }
            }

            @Override
            public int read() throws IOException {
                int b = in.read();
                if (b == -1) onDone();
                return b;
            }

            @Override
            public int read(byte[] buf, int off, int len) throws IOException {
                int n = in.read(buf, off, len);
                if (n == -1) onDone();
                return n;
            }

            @Override
            public void close() throws IOException {
                try {
                    in.close();
                }
                finally {
                    onDone();
                }
            }
        };
    }

    private void changeState(State newState) {
        changeState(newState, state -> true, state -> false);
    }

    private void changeState(State newState, Predicate<State> precondition) {
        changeState(newState, precondition, state -> false);
    }

    private boolean changeState(State newState, Predicate<State> precondition, Predicate<State> ignoreCondition) {
        stateChangeLock.lock();
        try {
            if (ignoreCondition.test(state)) {
                return false;
            }
            if (!precondition.test(state)) {
                throw new IllegalStateException("Invalid state transition from " + state + " to " + newState);
            }
            state = newState;
            return true;
        }
        finally {
            stateChangeLock.unlock();
        }
    }

    @Override
    public long getSessionId() {
        return sessionId;
    }

    @Override
    public String getPath() {
        return context.getPathAndQuery();
    }

    @Override
    public Optional<String> getNegotiatedProtocol() {
        return context.getNegotiatedProtocol();
    }

    @Override
    public boolean isOpen() {
        return state == State.OPEN;
    }
}
