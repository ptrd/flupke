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
package tech.kwik.flupke.webtransport.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tech.kwik.flupke.Http3Client;
import tech.kwik.flupke.Http3ClientConnection;
import tech.kwik.flupke.HttpError;
import tech.kwik.flupke.HttpStream;
import tech.kwik.flupke.core.CapsuleProtocolStream;
import tech.kwik.flupke.impl.CapsuleProtocolStreamImpl;
import tech.kwik.flupke.impl.Http3ConnectionImpl;
import tech.kwik.flupke.test.ByteUtils;
import tech.kwik.flupke.test.FieldReader;
import tech.kwik.flupke.test.Http3ConnectionBuilder;
import tech.kwik.flupke.test.TestExecutor;
import tech.kwik.flupke.test.WriteableByteArrayInputStream;
import tech.kwik.flupke.webtransport.Session;
import tech.kwik.flupke.webtransport.WebTransportStream;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static tech.kwik.flupke.webtransport.Constants.WEBTRANSPORT_BUFFERED_STREAM_REJECTED;
import static tech.kwik.flupke.webtransport.Constants.WEBTRANSPORT_SESSION_GONE;

class SessionImplTest {

    private MockHttpConnectionBuilder builder;
    private ClientSessionFactoryImpl factory;
    private URI defaultWebtransportUri;

    @BeforeEach
    void setupDefaults() {
        defaultWebtransportUri = URI.create("https://example.com:443/webtransport");
        builder = new MockHttpConnectionBuilder();
    }

    @Test
    void callingOpenWhenAlreadyOpenShouldHaveNoEffect() throws Exception {
        // Given
        Session session = createSessionWith(builder.buildClient());

        // Then
        assertDoesNotThrow(() -> session.open());
    }

    @Test
    void creatingUnidirectionalStreamShouldSendStreamType() throws Exception {
        // Given
        Http3Client client = builder
                .withExtendedConnectStream(createOpenInputStream())
                .buildClient();
        Session session = createSessionWith(client);

        // When
        WebTransportStream wtUnidirectionalStream = session.createUnidirectionalStream();
        wtUnidirectionalStream.getOutputStream().write("anything".getBytes());

        // Then
        verify(builder.getHttp3connection()).createUnidirectionalStream(longThat(unidirectionalStreamType -> unidirectionalStreamType == 0x54));
    }

    @Test
    void creatingUnidirectionalStreamShouldSendSessionId() throws Exception {
        // Given
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Http3Client client = builder
                .withUnidirectionalStreamInputOuput(output)
                .buildClient();
        Session session = createSessionWith(client);

        // When
        WebTransportStream wtUnidirectionalStream = session.createUnidirectionalStream();
        wtUnidirectionalStream.getOutputStream().write("Hi".getBytes());

        // Then
        // The session id follows the stream type 0x54, which encoded as variable length integer is 0x4054
        assertThat(output.toByteArray()[2]).isEqualTo((byte) 0x04);
        assertThat(output.toByteArray()[3]).isEqualTo("H".getBytes(StandardCharsets.UTF_8)[0]);
    }

    @Test
    void creatingBidirectionalStreamShouldSendSignalValue() throws Exception {
        // Given
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Http3Client client = builder
                .withBidirectionalStreamInputOuput(new ByteArrayInputStream(new byte[0]), output)
                .buildClient();

        Session session = createSessionWith(client);

        // When
        WebTransportStream wtUnidirectionalStream = session.createBidirectionalStream();
        wtUnidirectionalStream.getOutputStream().write("anything".getBytes());

        // Then
        verify(builder.getHttp3connection()).createBidirectionalStream();
        // 0x41 is the signal value for bidirectional streams; encoded as variable length integer it is 0x4041!
        assertThat(output.toByteArray()[0]).isEqualTo((byte) 0x40);
        assertThat(output.toByteArray()[1]).isEqualTo((byte) 0x41);
    }

    @Test
    void creatingBidirectionalStreamShouldSendSessionId() throws Exception {
        // Given
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Http3Client client = builder
                .withBidirectionalStreamInputOuput(new ByteArrayInputStream(new byte[0]), output)
                .buildClient();

        Session session = createSessionWith(client);

        // When
        WebTransportStream wtUnidirectionalStream = session.createBidirectionalStream();
        wtUnidirectionalStream.getOutputStream().write("anything".getBytes());

        // Then
        verify(builder.getHttp3connection()).createBidirectionalStream();
        assertThat(output.toByteArray()[2]).isEqualTo((byte) 0x04);
    }

    @Test
    void whenSettingUnidirectionalStreamHandlerTheSessionStreamHandlerWillReceiveIt() throws Exception {
        // Given
        Http3Client client = builder
                .withExtendedConnectStream(createOpenInputStream())
                .buildClient();
        Session session = createSessionWith(client);

        Consumer<HttpStream> handler = captureHttpConnectionUnidirectionalStreamHandler(builder.getHttp3connection());

        AtomicReference<String> receivedMessage = new AtomicReference<>();

        // When session registers a handler for unidirectional streams
        session.setUnidirectionalStreamReceiveHandler(stream -> {
            receivedMessage.set(readStringFrom(stream.getInputStream()));
        });

        // And When the peer sends something on a (new) unidirectional stream
        String binarySessionId = "\u0004";  // (one byte, just 0x04)
        handler.accept(unidirectionalHttpStreamWith(new ByteArrayInputStream((binarySessionId + "Hello from peer!").getBytes(StandardCharsets.UTF_8))));

        // Then the session handler receives it
        assertThat(receivedMessage.get()).isEqualTo("Hello from peer!");
    }

    @Test
    void settingHandlerToNullValueShouldBePrevented() throws Exception {
        // Given
        Http3Client client = builder
                .buildClient();
        Session session = createSessionWith(client);

        assertThatThrownBy(() ->
                // When
                session.setUnidirectionalStreamReceiveHandler(null))
                // Then
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void whenCreatingSessionWithUnidirectionalStreamHandlerTheSessionStreamHandlerWillReceive() throws Exception {
        // Given
        Http3Client client = builder
                .withExtendedConnectStream(createOpenInputStream())
                .buildClient();

        AtomicReference<String> receivedMessage = new AtomicReference<>();
        Consumer<WebTransportStream> unidirectionalStreamHandler = stream -> {
            receivedMessage.set(readStringFrom(stream.getInputStream()));
        };
        createSessionWith(client, unidirectionalStreamHandler, s -> {});
        Consumer<HttpStream> handler = captureHttpConnectionUnidirectionalStreamHandler(builder.getHttp3connection());

        // When the peer sends something on a (new) unidirectional stream
        String binarySessionId = "\u0004";  // (one byte, just 0x04)
        handler.accept(unidirectionalHttpStreamWith(new ByteArrayInputStream((binarySessionId + "Hello from peer!").getBytes(StandardCharsets.UTF_8))));

        // Then the session handler receives it
        assertThat(receivedMessage.get()).isEqualTo("Hello from peer!");
    }

    @Test
    void whenSettingBidirectionalStreamHandlerTheSessionStreamHandlerWillReceiveIt() throws Exception {
        // Given
        Http3Client client = builder
                .withExtendedConnectStream(createOpenInputStream())
                .buildClient();

        AtomicReference<String> receivedMessage = new AtomicReference<>();
        Session session = createSessionWith(client);
        Consumer<HttpStream> handler = captureHttpConnectionBidirectionalStreamHandler(builder.getHttp3connection());

        // When session registers a handler for bidirectional streams
        session.setBidirectionalStreamReceiveHandler(stream -> {
            receivedMessage.set(readStringFrom(stream.getInputStream()));
        });

        // And When the peer sends something on a (new) unidirectional stream
        // 0x41 is the signal value for bidirectional streams; encoded as variable length integer it is 0x4041!
        String binarySignalValue = "\u0040\u0041";
        String binarySessionId = "\u0004";  // (one byte, just 0x04)
        handler.accept(httpStreamWith(new ByteArrayInputStream((binarySignalValue + binarySessionId + "Hello from peer!").getBytes(StandardCharsets.UTF_8))));

        // Then the session handler receives it
        assertThat(receivedMessage.get()).isEqualTo("Hello from peer!");
    }

    @Test
    void whenCreatingSessionWithBidirectionalStreamHandlerTheSessionStreamHandlerWillReceive() throws Exception {
        // Given
        Http3Client client = builder
                .withExtendedConnectStream(createOpenInputStream())
                .buildClient();

        AtomicReference<String> receivedMessage = new AtomicReference<>();
        Consumer<WebTransportStream> bidirectionalStreamHandler = stream -> {
            receivedMessage.set(readStringFrom(stream.getInputStream()));
        };
        createSessionWith(client, s -> {}, bidirectionalStreamHandler);
        Consumer<HttpStream> handler = captureHttpConnectionBidirectionalStreamHandler(builder.getHttp3connection());

        // And When the peer sends something on a (new) bidirectional stream
        // 0x41 is the signal value for bidirectional streams; encoded as variable length integer it is 0x4041!
        String binarySignalValue = "\u0040\u0041";
        String binarySessionId = "\u0004";  // (one byte, just 0x04)
        handler.accept(httpStreamWith(new ByteArrayInputStream((binarySignalValue + binarySessionId + "Hello from peer!").getBytes(StandardCharsets.UTF_8))));

        // Then the session handler receives it
        assertThat(receivedMessage.get()).isEqualTo("Hello from peer!");
    }

    @Test
    void whenNoHandlerSet() throws Exception {
        // Given
        Http3Client client = builder
                .buildClient();
        Session session = createSessionWith(client);

        Consumer<HttpStream> handler = captureHttpConnectionUnidirectionalStreamHandler(builder.getHttp3connection());

        AtomicReference<String> receivedMessage = new AtomicReference<>();

        // When no handler is registered

        // And When the peer sends something on a (new) unidirectional stream
        String binarySessionId = "\u0004";  // (one byte, just 0x04)
        handler.accept(httpStreamWith(new ByteArrayInputStream((binarySessionId + "Going nowhere").getBytes(StandardCharsets.UTF_8))));

        // Then
        // Nothing (expect no exception)
    }

    @Test
    void whenSessionIsCreatedCapsuleParserShouldHaveBeenRegistered() throws Exception {
        // Given
        HttpStream connectStream = mock(HttpStream.class);
        when(connectStream.getInputStream()).thenReturn(new WriteableByteArrayInputStream());
        CapsuleProtocolStream capsuleProtocolStream = spy(new CapsuleProtocolStreamImpl(connectStream));

        // When
        Session session = new SessionImpl(mock(Http3ClientConnection.class), mock(WebTransportContext.class), capsuleProtocolStream, s -> {}, s -> {}, factory);

        // Then
        verify(capsuleProtocolStream).registerCapsuleParser(anyLong(), any(Function.class));
    }

    @Test
    void whenReceivingCloseTheCallbackIsCalled() throws Exception {
        // Given
        WriteableByteArrayInputStream inputStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(inputStream)
                .buildClient();

        BiConsumer<Long, String> sessionTerminatedEventListener = mock(BiConsumer.class);
        Session session = createSessionWith(client);
        session.registerSessionTerminatedEventListener(sessionTerminatedEventListener);

        // When
        String closeWebtransportSessionCapsuleBinary = "68430400000009";
        inputStream.write(ByteUtils.hexToBytes(closeWebtransportSessionCapsuleBinary));
        // Processing connect stream happens async, so give other thread a chance to proces
        Thread.sleep(10);

        // Then
        ArgumentCaptor<Long> errorCodeCaptor = ArgumentCaptor.forClass(Long.class);
        verify(sessionTerminatedEventListener).accept(errorCodeCaptor.capture(), anyString());
        assertThat(errorCodeCaptor.getValue()).isEqualTo(9L);
    }

    @Test
    void whenReadingConnectStreamIsClosedSessionIsClosed() throws Exception {
        // Given
        WriteableByteArrayInputStream inputStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(inputStream)
                .buildClient();
        Session session = createSessionWith(client);

        BiConsumer<Long, String> sessionTerminatedEventListener = mock(BiConsumer.class);
        session.registerSessionTerminatedEventListener(sessionTerminatedEventListener);

        // When
        inputStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        ArgumentCaptor<Long> errorCodeCaptor = ArgumentCaptor.forClass(Long.class);
        verify(sessionTerminatedEventListener).accept(errorCodeCaptor.capture(), anyString());
        assertThat(errorCodeCaptor.getValue()).isEqualTo(0L);
    }

    @Test
    void floodOfEmptyUnknownCapsulesOnConnectStreamShouldTerminateSession() throws Exception {
        // Given
        int numberOfCapsules = 1_000_000;
        byte[] data = new byte[numberOfCapsules * 2];
        for (int i = 0; i < numberOfCapsules; i++) {
            data[2 * i] = 0x22;      // unknown capsule type (no parser registered)
            data[2 * i + 1] = 0x00;  // capsule length: 0
        }
        // After the flood, the stream stays open (reads block), so the session can only terminate because the flood is detected.
        InputStream inputStream = new SequenceInputStream(new ByteArrayInputStream(data), createOpenInputStream());
        Http3Client client = builder
                .withExtendedConnectStream(inputStream)
                .buildClient();

        // When
        Session session = createSessionWith(client);
        // Processing connect stream happens async, so give other thread a chance to process
        long deadline = System.currentTimeMillis() + 1000;
        do {
            Thread.sleep(10);
        }
        while (session.isOpen() && System.currentTimeMillis() < deadline);

        // Then
        assertThat(session.isOpen()).isFalse();
    }

    @Test
    void whenMaxSessionsIsReachedCreateSessionShouldFail() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        ClientSessionFactoryImpl clientSessionFactory = new ClientSessionFactoryImpl(defaultWebtransportUri, client, null);
        clientSessionFactory.createSession(defaultWebtransportUri);

        // When
        assertThatThrownBy(() -> clientSessionFactory.createSession(defaultWebtransportUri))
                // Then
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Maximum number of sessions");
    }

    @Test
    void withMaxSessionReachedWhenSessionIsClosedNewOneCanBeOpenedImmediately() throws Exception {
        // Given
        WriteableByteArrayInputStream inputStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(inputStream)
                .buildClient();
        ClientSessionFactoryImpl clientSessionFactory = new ClientSessionFactoryImpl(defaultWebtransportUri, client, null);
        Session firstSession = clientSessionFactory.createSession(defaultWebtransportUri);

        // Register a listener that will open a new session when the first one is closed
        AtomicReference<Session> newSession = new AtomicReference<>();
        firstSession.registerSessionTerminatedEventListener((errorCode, reason) -> {
            try {
                newSession.set(clientSessionFactory.createSession(defaultWebtransportUri));
            }
            catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        // When
        inputStream.close();

        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        assertThat(newSession.get()).isNotNull();
    }

    @Test
    void whenReadingConnectStreamFailsSessionIsClosed() throws Exception {
        // Given
        WriteableByteArrayInputStream inputStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(inputStream)
                .buildClient();
        Session session = createSessionWith(client);

        BiConsumer<Long, String> sessionTerminatedEventListener = mock(BiConsumer.class);
        session.registerSessionTerminatedEventListener(sessionTerminatedEventListener);

        // When
        String closeWebtransportSessionCapsuleBinary = "6843040000";  // 2 bytes missing
        inputStream.write(ByteUtils.hexToBytes(closeWebtransportSessionCapsuleBinary));
        inputStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        ArgumentCaptor<Long> errorCodeCaptor = ArgumentCaptor.forClass(Long.class);
        verify(sessionTerminatedEventListener).accept(errorCodeCaptor.capture(), anyString());
        assertThat(errorCodeCaptor.getValue()).isEqualTo(0L);
    }

    @Test
    void whenSessionIsClosedExistingUnidirectionalStreamsAreResetAndAborted() throws Exception {
        // Given
        HttpStream unidirectionalHttpStream = mockHttpStream();
        InputStream connectStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(connectStream)
                .with(unidirectionalHttpStream)
                .buildClient();
        Session session = createSessionWith(client);

        session.createUnidirectionalStream();

        // When
        connectStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        verify(unidirectionalHttpStream).resetStream(anyLong());
        verify(unidirectionalHttpStream, never()).abortReading(anyLong());
    }

    @Test
    void whenSessionIsClosedExistingPeerInitiatedUnidirectionalStreamsAreAborted() throws Exception {
        // Given
        InputStream connectStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(connectStream)
                .buildClient();

        Consumer<WebTransportStream> unidirectionalStreamHandler = stream -> {};
        createSessionWith(client, unidirectionalStreamHandler, null);
        Consumer<HttpStream> handler = captureHttpConnectionUnidirectionalStreamHandler(builder.getHttp3connection());

        // When the peer opens a unidirectional stream
        String binarySessionId = "\u0004";  // (one byte, just 0x04)
        HttpStream unidirectionalHttpStream = unidirectionalHttpStreamWith(new ByteArrayInputStream((binarySessionId + "Hello from peer!").getBytes(StandardCharsets.UTF_8)));
        handler.accept(unidirectionalHttpStream);

        // When
        connectStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(100);

        // Then
        verify(unidirectionalHttpStream).abortReading(anyLong());
        verify(unidirectionalHttpStream, never()).resetStream(anyLong());
    }

    @Test
    void whenSessionIsClosedExistingBidirectionalStreamsAreResetAndAborted() throws Exception {
        // Given
        HttpStream bidirectionalHttpStream = mockHttpStream();
        InputStream connectStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(connectStream)
                .with(bidirectionalHttpStream)
                .buildClient();

        Session session = createSessionWith(client, null, null);
        session.createBidirectionalStream();

        // When
        connectStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        verify(bidirectionalHttpStream).resetStream(anyLong());
        verify(bidirectionalHttpStream).abortReading(anyLong());
    }

    @Test
    void whenOutputStreamOfUnidirectionalStreamIsClosedItIsNotRetainedBySession() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        Session session = createSessionWith(client);

        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();
        assertThat(sendingStreamsOf(session).size()).isEqualTo(1);

        // When
        unidirectionalStream.getOutputStream().close();

        // Then
        assertThat(sendingStreamsOf(session).size()).isEqualTo(0);
    }

    @Test
    void whenBothStreamsOfBidirectionalStreamAreClosedItIsNotRetainedBySession() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        Session session = createSessionWith(client);

        WebTransportStream bidirectionalStream = session.createBidirectionalStream();
        assertThat(sendingStreamsOf(session).size()).isEqualTo(1);
        assertThat(receivingStreamsOf(session).size()).isEqualTo(1);

        // When
        bidirectionalStream.getOutputStream().close();
        bidirectionalStream.getInputStream().close();

        // Then
        assertThat(sendingStreamsOf(session).size()).isEqualTo(0);
        assertThat(receivingStreamsOf(session).size()).isEqualTo(0);
    }

    @Test
    void whenBidirectionalStreamIsReadUntilEndOfStreamItsReceiveSideIsNotRetainedBySession() throws Exception {
        // Given
        Http3Client client = builder
                .withBidirectionalStreamInputOuput(new ByteArrayInputStream("Hello from peer!".getBytes(StandardCharsets.UTF_8)), new ByteArrayOutputStream())
                .buildClient();
        Session session = createSessionWith(client);

        WebTransportStream bidirectionalStream = session.createBidirectionalStream();

        // When the peer's data is read up to (and including) the end of the stream
        bidirectionalStream.getInputStream().readAllBytes();

        // Then
        assertThat(receivingStreamsOf(session).size()).isEqualTo(0);
        // And the send side is still retained, as it has not been closed
        assertThat(sendingStreamsOf(session).size()).isEqualTo(1);
    }

    @Test
    void whenPeerInitiatedUnidirectionalStreamIsReadUntilEndOfStreamItIsNotRetainedBySession() throws Exception {
        // Given
        Http3Client client = builder
                .withExtendedConnectStream(createOpenInputStream())
                .buildClient();

        Consumer<WebTransportStream> unidirectionalStreamHandler = stream -> readStringFrom(stream.getInputStream());
        Session session = createSessionWith(client, unidirectionalStreamHandler, null);
        Consumer<HttpStream> handler = captureHttpConnectionUnidirectionalStreamHandler(builder.getHttp3connection());

        // When the peer sends something on a (new) unidirectional stream and the handler reads it up to the end of the stream
        String binarySessionId = "\u0004";  // (one byte, just 0x04)
        handler.accept(unidirectionalHttpStreamWith(new ByteArrayInputStream((binarySessionId + "Hello from peer!").getBytes(StandardCharsets.UTF_8))));

        // Then
        assertThat(receivingStreamsOf(session).size()).isEqualTo(0);
    }

    @Test
    void closingOutputStreamTwiceShouldRemoveStreamFromSendingStreamsOnlyOnce() throws Exception {
        // Given
        HttpStream firstHttpStream = mockHttpStream();
        HttpStream secondHttpStream = mockHttpStream();
        Http3Client client = builder.buildClient();
        Session session = createSessionWith(client);
        when(builder.getHttp3connection().createUnidirectionalStream(anyLong())).thenReturn(firstHttpStream, secondHttpStream);

        WebTransportStream firstStream = session.createUnidirectionalStream();
        session.createUnidirectionalStream();  // remains open
        OutputStream outputStream = firstStream.getOutputStream();
        outputStream.close();

        // When
        assertDoesNotThrow(() -> outputStream.close());

        // Then only the stream that was closed has been removed
        assertThat(sendingStreamsOf(session).size()).isEqualTo(1);
        assertThat(sendingStreamsOf(session).contains(secondHttpStream)).isTrue();
    }

    @Test
    void closingInputStreamAfterEndOfStreamShouldRemoveStreamFromReceivingStreamsOnlyOnce() throws Exception {
        // Given
        HttpStream firstHttpStream = mockBidirectionalHttpStream("Hello from peer!");
        HttpStream secondHttpStream = mockBidirectionalHttpStream("Hello from peer!");
        Http3Client client = builder.buildClient();
        Session session = createSessionWith(client);
        when(builder.getHttp3connection().createBidirectionalStream()).thenReturn(firstHttpStream, secondHttpStream);

        WebTransportStream firstStream = session.createBidirectionalStream();
        session.createBidirectionalStream();  // remains open
        InputStream inputStream = firstStream.getInputStream();
        inputStream.readAllBytes();

        // When
        assertDoesNotThrow(() -> inputStream.close());

        // Then only the stream that was read until the end of the stream has been removed
        assertThat(receivingStreamsOf(session).size()).isEqualTo(1);
        assertThat(receivingStreamsOf(session).contains(secondHttpStream)).isTrue();
    }

    @Test
    void whenSessionIsClosedStreamsThatAreAlreadyClosedAreNotReset() throws Exception {
        // Given
        HttpStream unidirectionalHttpStream = mockHttpStream();
        InputStream connectStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(connectStream)
                .with(unidirectionalHttpStream)
                .buildClient();
        Session session = createSessionWith(client);

        session.createUnidirectionalStream().getOutputStream().close();

        // When
        connectStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        verify(unidirectionalHttpStream, never()).resetStream(anyLong());
    }

    @Test
    void onSessionUnidirectionalStreamCanBeOpened() throws Exception {
        // Given
        Http3Client client = builder
                .buildClient();
        Session session = createSessionWith(client);
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // When
        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();

        // Then
        assertThat(unidirectionalStream).isNotNull();
    }

    @Test
    void withClosedSessionNoNewUnidirectionalStreamCanBeOpened() throws Exception {
        // Given
        InputStream connectStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(connectStream)
                .buildClient();
        Session session = createSessionWith(client);
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // When
        connectStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        assertThatThrownBy(() -> session.createUnidirectionalStream())
                .isInstanceOf(IOException.class)
                .hasMessage("Session is closed");
    }

    @Test
    void withClosedSessionNoNewBidirectionalStreamCanBeOpened() throws Exception {
        // Given
        InputStream connectStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(connectStream)
                .buildClient();
        Session session = createSessionWith(client);
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // When
        connectStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        assertThatThrownBy(() -> session.createBidirectionalStream())
                .isInstanceOf(IOException.class)
                .hasMessage("Session is closed");
    }

    @Test
    void whenClosedUnidirectionalStreamHandlerIsNotCalledAnymoreWhenPeerOpensStream() throws Exception {
        // Given
        Http3Client client = builder
                .buildClient();
        Consumer<WebTransportStream> unidirectionalStreamHandler = mock(Consumer.class);
        SessionImpl session = (SessionImpl) createSessionWith(client, unidirectionalStreamHandler, null);
        session.close();

        // When
        HttpStream incomingUnidirectionalStream = httpStreamWith(new ByteArrayInputStream(new byte[0]));
        session.handleUnidirectionalStream(incomingUnidirectionalStream);

        // Then
        verify(unidirectionalStreamHandler, never()).accept(any());
        verify(incomingUnidirectionalStream).abortReading(anyLong());
    }

    @Test
    void whenClosedBidirectionalStreamHandlerIsNotCalledAnymoreWhenPeerOpensStream() throws Exception {
        // Given
        Http3Client client = builder
                .buildClient();
        Consumer<WebTransportStream> bidirectionalStreamHandler = mock(Consumer.class);
        SessionImpl session = (SessionImpl) createSessionWith(client, null, bidirectionalStreamHandler);
        session.close();

        // When
        HttpStream incomingBidirectionalStream = httpStreamWith(new ByteArrayInputStream(new byte[0]));
        session.handleBidirectionalStream(incomingBidirectionalStream);

        // Then
        verify(bidirectionalStreamHandler, never()).accept(any());
        verify(incomingBidirectionalStream).abortReading(anyLong());
        verify(incomingBidirectionalStream).resetStream(anyLong());
    }

    @Test
    void closingSessionShouldSendCloseWebtransportSessionCapsule() throws Exception {
        // Given
        ByteArrayOutputStream connectStreamOutput = new ByteArrayOutputStream();
        Http3Client client = builder
                .withExtendedConnectStream(new WriteableByteArrayInputStream(), connectStreamOutput)
                .buildClient();
        Session session = createSessionWith(client);

        // When
        session.close(0, "bye");

        // Then
        byte[] output = ((ByteArrayOutputStream) builder.getExtendedConnectStream().getOutputStream()).toByteArray();
        assertThat(output).isEqualTo(ByteUtils.hexToBytes("68430700000000627965"));
    }

    @Test
    void closingSessionShouldCallCallback() throws Exception {
        // Given
        Session session = createSessionWith(builder.buildClient());

        AtomicBoolean callbackCalled = new AtomicBoolean(false);
        session.registerSessionTerminatedEventListener((errorCode, reason) -> {
            callbackCalled.set(true);
        });

        // When
        session.close(0, "");

        // Then
        assertThat(callbackCalled.get()).isTrue();
    }

    @Test
    void whenReceivingCloseConnectStreamMustBeClosed() throws Exception {
        // Given
        WriteableByteArrayInputStream connectStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(connectStream)
                .buildClient();
        Session session = createSessionWith(client);

        // When
        String closeWebtransportSessionCapsuleBinary = "68430400000000";
        connectStream.write(ByteUtils.hexToBytes(closeWebtransportSessionCapsuleBinary));
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        verify(builder.getExtendedConnectStream().getOutputStream()).close();
    }

    @Test
    void callingCloseWhenAlreadyClosedShouldDoNothing() throws Exception {
        // Given
        Http3Client client = builder
                .buildClient();
        OutputStream connectOutputStream = builder.getExtendedConnectStream().getOutputStream();
        Session session = createSessionWith(client);
        session.close(0, "bye");
        clearInvocations(connectOutputStream);

        // When
        session.close(0, "bye");

        // Then
        verify(connectOutputStream, times(0)).write(any(byte[].class));
        verify(connectOutputStream, times(0)).close();
    }

    @Test
    void datagramsReceivedBeforeHandlerIsSetAreDeliveredOnceSessionIsOpened() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        TestExecutor testExecutor = new TestExecutor();
        var factory = new ClientSessionFactoryImpl(defaultWebtransportUri, client, testExecutor);
        Session session = factory.createSession(defaultWebtransportUri);

        // A datagram arrives before the user sets a datagram handler
        byte[] datagram = new byte[] { 1, 2, 3 };
        factory.handleEarlyDatagram(session.getSessionId(), datagram);

        // When the user sets a datagram handler
        AtomicReference<byte[]> received = new AtomicReference<>();
        session.setDatagramHandler(received::set);

        // And opens the session afterwards.
        session.open();
        testExecutor.executeAllPendingTasks();

        // Then the buffered datagram is delivered to the handler
        assertThat(received.get()).isEqualTo(datagram);
    }

    @Test
    void datagramsReceivedForOpenSessionWithoutHandlerDoNotUseUpEarlyDatagramBuffer() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        TestExecutor testExecutor = new TestExecutor();
        int maxDatagramsQueued = 3;
        var factory = new ClientSessionFactoryImpl(defaultWebtransportUri, client, testExecutor, 3, maxDatagramsQueued);
        Session session = factory.createSession(defaultWebtransportUri);
        session.open();
        testExecutor.executeAllPendingTasks();

        // When datagrams arrive for the already opened session before the user sets a datagram handler
        for (int i = 0; i < maxDatagramsQueued; i++) {
            factory.handleEarlyDatagram(session.getSessionId(), new byte[] { (byte) i });
        }

        // Then the buffer still has room for datagrams of a session that is not yet created
        long nextSessionId = session.getSessionId() + 4;
        assertThat(factory.handleEarlyDatagram(nextSessionId, new byte[] { 42 })).isTrue();
    }

    @Test
    void datagramsReceivedForClosedSessionDoNotUseUpEarlyDatagramBuffer() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        TestExecutor testExecutor = new TestExecutor();
        int maxDatagramsQueued = 3;
        var factory = new ClientSessionFactoryImpl(defaultWebtransportUri, client, testExecutor, 3, maxDatagramsQueued);
        Session session = factory.createSession(defaultWebtransportUri);
        session.open();
        testExecutor.executeAllPendingTasks();
        session.close();

        // When datagrams for the closed session arrive late
        for (int i = 0; i < maxDatagramsQueued; i++) {
            factory.handleEarlyDatagram(session.getSessionId(), new byte[] { (byte) i });
        }

        // Then the buffer still has room for datagrams of a session that is not yet created
        long nextSessionId = session.getSessionId() + 4;
        assertThat(factory.handleEarlyDatagram(nextSessionId, new byte[] { 42 })).isTrue();
    }

    @Test
    void streamsQueuedForSessionThatIsClosedBeforeBeingOpenedDoNotUseUpStreamBuffer() throws Exception {
        // Given
        WriteableByteArrayInputStream connectStream = new WriteableByteArrayInputStream();
        Http3Client client = builder
                .withExtendedConnectStream(connectStream)
                .buildClient();
        int maxStreamsQueued = 1;
        var factory = new ClientSessionFactoryImpl(defaultWebtransportUri, client, new TestExecutor(), maxStreamsQueued, 3);
        factory.createSession(defaultWebtransportUri);  // session id 4, not opened yet
        Consumer<HttpStream> handler = captureHttpConnectionUnidirectionalStreamHandler(builder.getHttp3connection());

        // A peer-initiated stream arrives before the session is opened, so it is queued
        HttpStream streamForSession = unidirectionalHttpStreamWith(new ByteArrayInputStream(new byte[] { 0x04 }));
        handler.accept(streamForSession);
        verify(streamForSession, never()).abortReading(WEBTRANSPORT_BUFFERED_STREAM_REJECTED);

        // When the session is closed by the peer before it was opened
        connectStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(100);

        // Then the queued stream is aborted, as the session is gone
        verify(streamForSession).abortReading(WEBTRANSPORT_SESSION_GONE);

        // And the buffer has room again for a stream of a session that is not yet created
        HttpStream streamForNextSession = unidirectionalHttpStreamWith(new ByteArrayInputStream(new byte[] { 0x08 }));
        handler.accept(streamForNextSession);
        verify(streamForNextSession, never()).abortReading(WEBTRANSPORT_BUFFERED_STREAM_REJECTED);
    }

    @Test
    void whenSessionIsClosedItsDatagramHandlerIsNotRetainedByConnection() throws Exception {
        // Given
        Http3ConnectionImpl http3Connection = new Http3ConnectionBuilder().withDatagramEnabled().build();
        SessionImpl session = createSessionOn(http3Connection, 4L, createOpenInputStream());
        session.open();
        session.setDatagramHandler(data -> {});
        assertThat(datagramHandlersOf(http3Connection).containsKey(4L)).isTrue();

        // When
        session.close();

        // Then
        assertThat(datagramHandlersOf(http3Connection).containsKey(4L)).isFalse();
    }

    @Test
    void whenSessionIsClosedByPeerItsDatagramHandlerIsNotRetainedByConnection() throws Exception {
        // Given
        Http3ConnectionImpl http3Connection = new Http3ConnectionBuilder().withDatagramEnabled().build();
        WriteableByteArrayInputStream connectStream = new WriteableByteArrayInputStream();
        SessionImpl session = createSessionOn(http3Connection, 4L, connectStream);
        session.open();
        session.setDatagramHandler(data -> {});
        assertThat(datagramHandlersOf(http3Connection).containsKey(4L)).isTrue();

        // When
        connectStream.close();
        // Processing connect stream happens async, so give other thread a chance to process
        Thread.sleep(10);

        // Then
        assertThat(datagramHandlersOf(http3Connection).containsKey(4L)).isFalse();
    }

    @Test
    void resetStreamShouldMapApplicationErrorCodeIntoWebTransportApplicationErrorRange() throws Exception {
        // Given
        HttpStream firstHttpStream = mockHttpStream();
        HttpStream secondHttpStream = mockHttpStream();
        HttpStream thirdHttpStream = mockHttpStream();
        HttpStream fourthHttpStream = mockHttpStream();
        Http3Client client = builder.buildClient();
        Session session = createSessionWith(client);
        when(builder.getHttp3connection().createBidirectionalStream()).thenReturn(firstHttpStream, secondHttpStream, thirdHttpStream, fourthHttpStream);

        // When
        session.createBidirectionalStream().resetStream(0x00000000L);
        session.createBidirectionalStream().resetStream(0x0000001dL);
        session.createBidirectionalStream().resetStream(0x0000001eL);
        session.createBidirectionalStream().resetStream(0xffffffffL);

        // Then
        // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-17.html#section-4.4
        // "WebTransport implementations MUST remap those error codes into the error range reserved for
        //  WT_APPLICATION_ERROR, where 0x00000000 corresponds to 0x52e4a40fa8db, and 0xffffffff corresponds to
        //  0x52e5ac983162. Note that there are codepoints inside that range of form "0x1f * N + 0x21" that are reserved
        //  by Section 8.1 of [HTTP3]; those have to be skipped when mapping the error codes"
        verify(firstHttpStream).resetStream(0x52e4a40fa8dbL);
        verify(secondHttpStream).resetStream(0x52e4a40fa8f8L);
        verify(thirdHttpStream).resetStream(0x52e4a40fa8faL);  // 0x52e4a40fa8f9 is reserved
        verify(fourthHttpStream).resetStream(0x52e5ac983162L);
    }

    @Test
    void abortReadingShouldMapApplicationErrorCodeIntoWebTransportApplicationErrorRange() throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        Http3Client client = builder
                .with(httpStream)
                .buildClient();
        Session session = createSessionWith(client);
        WebTransportStream bidirectionalStream = session.createBidirectionalStream();

        // When
        bidirectionalStream.abortReading(0xffffffffL);

        // Then
        verify(httpStream).abortReading(0x52e5ac983162L);
    }

    @ParameterizedTest
    @ValueSource(longs = { -1, 0x100000000L })
    void applicationErrorCodeThatIsNotAnUnsigned32BitIntegerShouldBeRefused(long applicationErrorCode) throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        Http3Client client = builder
                .with(httpStream)
                .withReliableStreamReset()
                .buildClient();
        Session session = createSessionWith(client);
        WebTransportStream bidirectionalStream = session.createBidirectionalStream();
        bidirectionalStream.getOutputStream().write("anything".getBytes());

        // When
        assertThatThrownBy(() -> bidirectionalStream.resetStream(applicationErrorCode))
                // Then
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bidirectionalStream.resetStream(applicationErrorCode, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bidirectionalStream.abortReading(applicationErrorCode))
                .isInstanceOf(IllegalArgumentException.class);
        verify(httpStream, never()).resetStream(anyLong());
        verify(httpStream, never()).resetStreamAt(anyLong(), anyLong());
        verify(httpStream, never()).abortReading(anyLong());
    }

    @ParameterizedTest
    @ValueSource(longs = { 4, 64 })
    void resettingUnidirectionalStreamShouldDeliverStreamHeaderReliablyWhenPeerSupportsReliableStreamReset(long sessionId) throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        Http3Client client = builder
                .with(httpStream)
                .withReliableStreamReset()
                .buildClient();
        when(builder.getExtendedConnectStream().getStreamId()).thenReturn(sessionId);
        Session session = createSessionWith(client);
        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();
        int headerSize = bytesWrittenTo(httpStream);
        unidirectionalStream.getOutputStream().write("anything".getBytes());

        // When
        unidirectionalStream.resetStream(1);

        // Then
        // https://www.ietf.org/archive/id/draft-ietf-webtrans-http3-17.html#section-4.4
        // "To prevent this, WebTransport implementations MUST use the RESET_STREAM_AT frame [RESET-STREAM-AT] when
        //  resetting a WebTransport data stream, with a Reliable Size set to the size of the WebTransport header on that
        //  stream plus any offset provided by the application"
        assertThat(headerSize).isEqualTo(sessionId < 64 ? 3 : 4);
        verify(httpStream).resetStreamAt(0x52e4a40fa8dcL, headerSize);
        verify(httpStream, never()).resetStream(anyLong());
    }

    @ParameterizedTest
    @ValueSource(longs = { 4, 64 })
    void resettingBidirectionalStreamShouldDeliverStreamHeaderReliablyWhenPeerSupportsReliableStreamReset(long sessionId) throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        Http3Client client = builder
                .with(httpStream)
                .withReliableStreamReset()
                .buildClient();
        when(builder.getExtendedConnectStream().getStreamId()).thenReturn(sessionId);
        Session session = createSessionWith(client);
        WebTransportStream bidirectionalStream = session.createBidirectionalStream();
        int headerSize = bytesWrittenTo(httpStream);
        bidirectionalStream.getOutputStream().write("anything".getBytes());

        // When
        bidirectionalStream.resetStream(1);

        // Then
        assertThat(headerSize).isEqualTo(sessionId < 64 ? 3 : 4);
        verify(httpStream).resetStreamAt(0x52e4a40fa8dcL, headerSize);
        verify(httpStream, never()).resetStream(anyLong());
    }

    @Test
    void applicationReliableSizeShouldBeAddedToStreamHeader() throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        Http3Client client = builder
                .with(httpStream)
                .withReliableStreamReset()
                .buildClient();
        Session session = createSessionWith(client);
        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();
        int headerSize = bytesWrittenTo(httpStream);
        unidirectionalStream.getOutputStream().write("0123456789".getBytes());

        // When
        unidirectionalStream.resetStream(1, 6);

        // Then
        verify(httpStream).resetStreamAt(0x52e4a40fa8dcL, headerSize + 6);
    }

    @Test
    void negativeApplicationReliableSizeShouldBeRefused() throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        Http3Client client = builder
                .with(httpStream)
                .withReliableStreamReset()
                .buildClient();
        Session session = createSessionWith(client);
        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();
        unidirectionalStream.getOutputStream().write("anything".getBytes());

        // When
        assertThatThrownBy(() -> unidirectionalStream.resetStream(1, -1))
                // Then
                .isInstanceOf(IllegalArgumentException.class);
        verify(httpStream, never()).resetStream(anyLong());
        verify(httpStream, never()).resetStreamAt(anyLong(), anyLong());
    }

    @Test
    void resettingStreamShouldUseResetStreamWhenPeerDoesNotSupportReliableStreamReset() throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        Http3Client client = builder
                .with(httpStream)
                .buildClient();
        Session session = createSessionWith(client);
        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();
        unidirectionalStream.getOutputStream().write("0123456789".getBytes());

        // When
        unidirectionalStream.resetStream(1, 6);

        // Then
        verify(httpStream).resetStream(0x52e4a40fa8dcL);
        verify(httpStream, never()).resetStreamAt(anyLong(), anyLong());
    }

    @Test
    void resettingPeerInitiatedBidirectionalStreamShouldUseResetStreamAsItCarriesNoStreamHeader() throws Exception {
        // Given
        Http3Client client = builder
                .withReliableStreamReset()
                .buildClient();
        AtomicReference<WebTransportStream> peerInitiatedStream = new AtomicReference<>();
        SessionImpl session = (SessionImpl) createSessionWith(client, s -> {}, peerInitiatedStream::set);
        HttpStream httpStream = httpStreamWith(new ByteArrayInputStream(new byte[0]));
        session.handleBidirectionalStream(httpStream);

        // When
        peerInitiatedStream.get().resetStream(1);

        // Then
        verify(httpStream).resetStream(0x52e4a40fa8dcL);
        verify(httpStream, never()).resetStreamAt(anyLong(), anyLong());
    }

    @Test
    void resettingPeerInitiatedBidirectionalStreamShouldDeliverApplicationReliableSizeReliably() throws Exception {
        // Given
        Http3Client client = builder
                .withReliableStreamReset()
                .buildClient();
        AtomicReference<WebTransportStream> peerInitiatedStream = new AtomicReference<>();
        SessionImpl session = (SessionImpl) createSessionWith(client, s -> {}, peerInitiatedStream::set);
        HttpStream httpStream = httpStreamWith(new ByteArrayInputStream(new byte[0]));
        session.handleBidirectionalStream(httpStream);

        // When
        peerInitiatedStream.get().resetStream(1, 6);

        // Then
        verify(httpStream).resetStreamAt(0x52e4a40fa8dcL, 6);
    }

    @Test
    void whenStreamIsResetItIsNotRetainedBySession() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        Session session = createSessionWith(client);
        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();
        assertThat(sendingStreamsOf(session).size()).isEqualTo(1);

        // When
        unidirectionalStream.resetStream(1);

        // Then
        assertThat(sendingStreamsOf(session).size()).isEqualTo(0);
    }

    @Test
    void whenReadingIsAbortedStreamIsNotRetainedBySession() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        Session session = createSessionWith(client);
        WebTransportStream bidirectionalStream = session.createBidirectionalStream();
        assertThat(receivingStreamsOf(session).size()).isEqualTo(1);

        // When
        bidirectionalStream.abortReading(1);

        // Then
        assertThat(receivingStreamsOf(session).size()).isEqualTo(0);
        // And the send side is still retained, as it has not been closed or reset
        assertThat(sendingStreamsOf(session).size()).isEqualTo(1);
    }

    @Test
    void abortingReadingOfPeerInitiatedUnidirectionalStreamShouldAbortItAndNotRetainIt() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        AtomicReference<WebTransportStream> peerInitiatedStream = new AtomicReference<>();
        SessionImpl session = (SessionImpl) createSessionWith(client, peerInitiatedStream::set, s -> {});
        HttpStream httpStream = unidirectionalHttpStreamWith(new ByteArrayInputStream(new byte[0]));
        session.handleUnidirectionalStream(httpStream);
        assertThat(receivingStreamsOf(session).size()).isEqualTo(1);

        // When
        peerInitiatedStream.get().abortReading(1);

        // Then
        verify(httpStream).abortReading(0x52e4a40fa8dcL);
        assertThat(receivingStreamsOf(session).size()).isEqualTo(0);
    }

    @Test
    void resettingPeerInitiatedUnidirectionalStreamShouldDoNothing() throws Exception {
        // Given
        Http3Client client = builder
                .withReliableStreamReset()
                .buildClient();
        AtomicReference<WebTransportStream> peerInitiatedStream = new AtomicReference<>();
        SessionImpl session = (SessionImpl) createSessionWith(client, peerInitiatedStream::set, s -> {});
        HttpStream httpStream = unidirectionalHttpStreamWith(new ByteArrayInputStream(new byte[0]));
        session.handleUnidirectionalStream(httpStream);

        // When
        peerInitiatedStream.get().resetStream(1);
        peerInitiatedStream.get().resetStream(1, 6);

        // Then
        verify(httpStream, never()).resetStream(anyLong());
        verify(httpStream, never()).resetStreamAt(anyLong(), anyLong());
        assertThat(receivingStreamsOf(session).size()).isEqualTo(1);
    }

    @Test
    void resettingPeerInitiatedUnidirectionalStreamWithInvalidArgumentsShouldBeRefused() throws Exception {
        // Given
        Http3Client client = builder.buildClient();
        AtomicReference<WebTransportStream> peerInitiatedStream = new AtomicReference<>();
        SessionImpl session = (SessionImpl) createSessionWith(client, peerInitiatedStream::set, s -> {});
        session.handleUnidirectionalStream(unidirectionalHttpStreamWith(new ByteArrayInputStream(new byte[0])));
        WebTransportStream unidirectionalStream = peerInitiatedStream.get();

        // When
        assertThatThrownBy(() -> unidirectionalStream.resetStream(-1))
                // Then
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> unidirectionalStream.resetStream(0x100000000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> unidirectionalStream.resetStream(0x100000000L, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> unidirectionalStream.resetStream(1, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void applicationReliableSizeThatOverflowsWhenAddedToStreamHeaderShouldBeRefused() throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        Http3Client client = builder
                .with(httpStream)
                .withReliableStreamReset()
                .buildClient();
        Session session = createSessionWith(client);
        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();
        int headerSize = bytesWrittenTo(httpStream);

        // When
        assertThatThrownBy(() -> unidirectionalStream.resetStream(1, Long.MAX_VALUE))
                // Then
                .isInstanceOf(IllegalArgumentException.class);
        verify(httpStream, never()).resetStream(anyLong());
        verify(httpStream, never()).resetStreamAt(anyLong(), anyLong());

        // And the largest size that does not overflow is left to the stream to check
        unidirectionalStream.resetStream(1, Long.MAX_VALUE - headerSize);
        verify(httpStream).resetStreamAt(0x52e4a40fa8dcL, Long.MAX_VALUE);
    }

    @Test
    void whenResettingStreamIsRefusedItIsStillRetainedBySession() throws Exception {
        // Given
        HttpStream httpStream = mockHttpStream();
        doThrow(new IllegalArgumentException("reliable size cannot exceed the number of bytes written to the stream"))
                .when(httpStream).resetStreamAt(anyLong(), anyLong());
        Http3Client client = builder
                .with(httpStream)
                .withReliableStreamReset()
                .buildClient();
        Session session = createSessionWith(client);
        WebTransportStream unidirectionalStream = session.createUnidirectionalStream();
        unidirectionalStream.getOutputStream().write("anything".getBytes());

        // When
        assertThatThrownBy(() -> unidirectionalStream.resetStream(1, 1000))
                // Then
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(sendingStreamsOf(session).contains(httpStream)).isTrue();

        // And it is still reset when the session is closed
        session.close();
        verify(httpStream).resetStream(WEBTRANSPORT_SESSION_GONE);
    }

    private static int bytesWrittenTo(HttpStream httpStream) {
        return ((ByteArrayOutputStream) httpStream.getOutputStream()).size();
    }

    private SessionImpl createSessionOn(Http3ConnectionImpl http3Connection, long sessionId, InputStream connectStreamInput) {
        HttpStream connectHttpStream = mock(HttpStream.class);
        when(connectHttpStream.getStreamId()).thenReturn(sessionId);
        when(connectHttpStream.getInputStream()).thenReturn(connectStreamInput);
        when(connectHttpStream.getOutputStream()).thenReturn(new ByteArrayOutputStream());
        return new SessionImpl(http3Connection, new WebTransportContext(defaultWebtransportUri),
                new CapsuleProtocolStreamImpl(connectHttpStream), mock(SessionFactory.class));
    }

    private static Map<Long, Consumer<byte[]>> datagramHandlersOf(Http3ConnectionImpl http3Connection) throws Exception {
        return (Map<Long, Consumer<byte[]>>) new FieldReader(http3Connection, Http3ConnectionImpl.class, "datagramHandlers").read();
    }

    /**
     * Returns an input stream that is open but empty, so any read will block forever.
     * @return
     */
    private static InputStream createOpenInputStream() {
        return new WriteableByteArrayInputStream();
    }

    private Session createSessionWith(Http3Client client) throws Exception {
        Session session = new ClientSessionFactoryImpl(defaultWebtransportUri, client, null).createSession(defaultWebtransportUri);
        session.open();
        return session;
    }

    private Session createSessionWith(Http3Client client, boolean openImmediately) throws Exception {
        Session session = new ClientSessionFactoryImpl(defaultWebtransportUri, client, null).createSession(defaultWebtransportUri);
        if (openImmediately) {
            session.open();
        }
        return session;
    }

    private static HttpStream mockHttpStream() {
        HttpStream bidirectionalHttpStream = mock(HttpStream.class);
        when(bidirectionalHttpStream.getOutputStream()).thenReturn(new ByteArrayOutputStream());
        return bidirectionalHttpStream;
    }

    private static HttpStream mockBidirectionalHttpStream(String dataFromPeer) {
        HttpStream httpStream = mock(HttpStream.class);
        when(httpStream.getOutputStream()).thenReturn(new ByteArrayOutputStream());
        when(httpStream.getInputStream()).thenReturn(new ByteArrayInputStream(dataFromPeer.getBytes(StandardCharsets.UTF_8)));
        when(httpStream.isUnidirectional()).thenReturn(false);
        when(httpStream.isBidirectional()).thenReturn(true);
        return httpStream;
    }

    private static Queue<HttpStream> sendingStreamsOf(Session session) throws Exception {
        return (Queue<HttpStream>) new FieldReader(session, SessionImpl.class, "sendingStreams").read();
    }

    private static Queue<HttpStream> receivingStreamsOf(Session session) throws Exception {
        return (Queue<HttpStream>) new FieldReader(session, SessionImpl.class, "receivingStreams").read();
    }

    private Session createSessionWith(Http3Client client, Consumer<WebTransportStream> unidirectionalStreamHandler, Consumer<WebTransportStream> bidirectionalStreamHandler) throws IOException, HttpError {
        Session session = new ClientSessionFactoryImpl(defaultWebtransportUri, client, null).createSession(defaultWebtransportUri, unidirectionalStreamHandler, bidirectionalStreamHandler);
        session.open();
        return session;
    }

    static Consumer<HttpStream> captureHttpConnectionUnidirectionalStreamHandler(Http3ClientConnection http3Connection) {
        ArgumentCaptor<Consumer<HttpStream>> handlerCapturer = ArgumentCaptor.forClass(Consumer.class);
        verify(http3Connection).registerUnidirectionalStreamType(longThat(type -> type == 0x54), handlerCapturer.capture());
        Consumer<HttpStream> handler = handlerCapturer.getValue();
        return handler;
    }

    static Consumer<HttpStream> captureHttpConnectionBidirectionalStreamHandler(Http3ClientConnection http3Connection) {
        ArgumentCaptor<Consumer<HttpStream>> handlerCapturer = ArgumentCaptor.forClass(Consumer.class);
        verify(http3Connection).registerBidirectionalStreamHandler(handlerCapturer.capture());
        Consumer<HttpStream> handler = handlerCapturer.getValue();
        return handler;
    }

    static HttpStream unidirectionalHttpStreamWith(ByteArrayInputStream byteArrayInputStream) {
        HttpStream mock = mock(HttpStream.class);
        when(mock.getInputStream()).thenReturn(byteArrayInputStream);
        when(mock.isUnidirectional()).thenReturn(true);
        when(mock.isBidirectional()).thenReturn(false);

        return mock;
    }
    static HttpStream httpStreamWith(ByteArrayInputStream byteArrayInputStream) {
        HttpStream mock = mock(HttpStream.class);
        when(mock.getInputStream()).thenReturn(byteArrayInputStream);
        when(mock.isUnidirectional()).thenReturn(false);
        when(mock.isBidirectional()).thenReturn(true);
        return mock;
    }

    private String readStringFrom(InputStream inputStream) {
        try {
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}