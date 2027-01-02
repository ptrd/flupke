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
package tech.kwik.flupke.server.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.server.ServerConnection;
import tech.kwik.flupke.HttpStream;
import tech.kwik.flupke.impl.ConnectionError;
import tech.kwik.flupke.impl.HeadersFrame;
import tech.kwik.flupke.impl.Http3ConnectionImpl;
import tech.kwik.flupke.impl.SettingsFrame;
import tech.kwik.flupke.server.*;
import tech.kwik.flupke.test.*;
import tech.kwik.flupke.webtransport.impl.WebTransportExtensionFactory;
import tech.kwik.qpack.Decoder;
import tech.kwik.qpack.Encoder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.ByteBuffer;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static java.util.Collections.emptyMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;
import static tech.kwik.flupke.impl.Http3ConnectionImpl.FRAME_TYPE_DATA;


public class Http3ServerConnectionImplTest {

    private static final long MAX_FIELD_SECTION_SIZE = 1024;

    private ExecutorService executor = Executors.newSingleThreadExecutor();
    private NoOpEncoderDecoderBuilder noOpEncoderDecoderBuilder;

    @BeforeEach
    void setUp() {
        noOpEncoderDecoderBuilder = new NoOpEncoderDecoderBuilder();
    }

    //region request handling
    @Test
    void handlerIsCalledWithMethodAndPathFromHeadersFrame() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "GET", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(handler).handleRequest(
                argThat(req ->
                        req.method().equals("GET") && req.path().equals("/index.html")),
                any(HttpServerResponse.class));
    }

    @Test
    void requestHeadersShouldBePassedToHandler() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "GET", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHeaders(Map.of("X-Custom-Header", "CustomValue"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(handler).handleRequest(
                argThat(req -> req.headers().firstValue("X-Custom-Header").orElse("").equals("CustomValue")),
                any(HttpServerResponse.class));
    }

    @Test
    void requestBodyShouldBePassedToHandler() throws Exception {
        // Given
        AtomicReference<String> bodyContent = new AtomicReference<>("");
        HttpRequestHandler handler = (request, response) -> {
            bodyContent.set(new String(request.body().readAllBytes()));
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        ByteBuffer requestData = ByteBuffer.allocate(600);
        requestData.put(fakeHeadersFrameData());
        requestData.put(new byte[] { FRAME_TYPE_DATA, 0x04, 0x62, 0x6f, 0x64, 0x79 });
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(requestData.array()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(bodyContent.get()).isEqualTo("body");
    }

    @Test
    void requestBodyStreamMayContainUnknownFrames() throws Exception {
        // Given
        AtomicReference<String> bodyContent = new AtomicReference<>("");
        HttpRequestHandler handler = (request, response) -> {
            bodyContent.set(new String(request.body().readAllBytes()));
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        byte[] streamData = new byte[] {
                FRAME_TYPE_DATA, 0x04, 0x62, 0x6f, 0x64, 0x79, // DATA frame with "body"
                0x21, 0x00,                                   // unknown frame type with zero length
                0x40, 0x40, 0x07, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, // unknown frame type with length and payload
                FRAME_TYPE_DATA, 0x04, 0x62, 0x6f, 0x64, 0x79  // another DATA frame with "body"
        };
        ByteBuffer requestData = ByteBuffer.allocate(600);
        requestData.put(fakeHeadersFrameData());
        requestData.put(streamData);
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(requestData.array()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(bodyContent.get()).isEqualTo("bodybody");
    }

    @Test
    void trailingHeadersFrameAfterRequestBodyShouldBeIgnored() throws Exception {
        // Given
        AtomicReference<String> bodyContent = new AtomicReference<>();
        HttpRequestHandler handler = (request, response) -> {
            bodyContent.set(new String(request.body().readAllBytes()));
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        ByteArrayOutputStream requestData = new ByteArrayOutputStream();
        requestData.write(fakeHeadersFrameData());
        requestData.write(ByteUtils.hexToBytes("00 04 626f6479"));
        requestData.write(fakeHeadersFrameData());
        requestData.write(ByteUtils.hexToBytes("21 00"));
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(requestData.toByteArray()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(bodyContent.get()).isEqualTo("body");
        QuicConnection quicConnection = (QuicConnection) new FieldReader(http3Connection, Http3ConnectionImpl.class, "quicConnection").read();
        verify(quicConnection, never()).close(anyLong(), any());
    }

    @Test
    void trailingHeadersFrameWithoutRequestBodyShouldBeIgnored() throws Exception {
        // Given
        AtomicReference<String> bodyContent = new AtomicReference<>();
        HttpRequestHandler handler = (request, response) -> {
            bodyContent.set(new String(request.body().readAllBytes()));
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        ByteArrayOutputStream requestData = new ByteArrayOutputStream();
        requestData.write(fakeHeadersFrameData());
        requestData.write(fakeHeadersFrameData());
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(requestData.toByteArray()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(bodyContent.get()).isEmpty();
        QuicConnection quicConnection = (QuicConnection) new FieldReader(http3Connection, Http3ConnectionImpl.class, "quicConnection").read();
        verify(quicConnection, never()).close(anyLong(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "03 01 00",                    // CANCEL_PUSH
            "04 00",                       // SETTINGS
            "05 01 00",                    // PUSH_PROMISE
            "07 01 00",                    // GOAWAY
            "0d 01 00",                    // MAX_PUSH_ID
            "02 00",                       // frame types reserved because they were used in HTTP/2
            "06 00",
            "08 00",
            "09 00",
            "01 02 fa1e 00 04 626f6479",   // DATA after the trailing HEADERS frame
            "01 02 fa1e 01 02 fa1e"        // HEADERS after the trailing HEADERS frame
    })
    void frameThatIsNotAllowedInRequestBodyShouldLeadToConnectionError(String frames) throws Exception {
        // Given
        HttpRequestHandler handler = (request, response) -> {
            request.body().readAllBytes();
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        ByteArrayOutputStream requestData = new ByteArrayOutputStream();
        requestData.write(fakeHeadersFrameData());
        requestData.write(ByteUtils.hexToBytes("00 04 626f6479"));
        requestData.write(ByteUtils.hexToBytes(frames));
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(requestData.toByteArray()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        QuicConnection quicConnection = (QuicConnection) new FieldReader(http3Connection, Http3ConnectionImpl.class, "quicConnection").read();
        verify(quicConnection).close(Http3ConnectionImpl.H3_FRAME_UNEXPECTED, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "21 00",                       // reserved frame type 0x21 (N = 0) with empty payload
            "4138 03 010203",              // reserved frame type 312 (N = 9) with non-empty payload
            "4157 00 4176 05 0102030405",  // reserved frame types 343 and 374
            "ee68bc2b47fb3e38 02 0102"     // reserved frame type encoded as 8-byte variable length integer
    })
    void reservedFramesBeforeHeadersFrameShouldBeIgnored(String reservedFrames) throws Exception {
        // Given
        AtomicReference<String> bodyContent = new AtomicReference<>("");
        HttpRequestHandler handler = (request, response) -> {
            bodyContent.set(new String(request.body().readAllBytes()));
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        ByteArrayOutputStream requestData = new ByteArrayOutputStream();
        requestData.write(ByteUtils.hexToBytes(reservedFrames));
        requestData.write(fakeHeadersFrameData());
        requestData.write(new byte[] { FRAME_TYPE_DATA, 0x04, 0x62, 0x6f, 0x64, 0x79 });
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(requestData.toByteArray()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(bodyContent.get()).isEqualTo("body");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "00 04 626f6479",        // DATA
            "04 00",                 // SETTINGS
            "02 00",                 // frame type reserved because it was used in HTTP/2
            "21 00 00 04 626f6479"   // reserved frame followed by DATA
    })
    void frameThatIsNotAllowedBeforeHeadersFrameShouldLeadToConnectionError(String frames) throws Exception {
        // Given
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "GET", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .buildServerConnection();

        ByteArrayOutputStream requestData = new ByteArrayOutputStream();
        requestData.write(ByteUtils.hexToBytes(frames));
        requestData.write(fakeHeadersFrameData());

        // When
        assertThatThrownBy(() ->
                http3Connection.readRequestHeadersFrame(new ByteArrayInputStream(requestData.toByteArray()), MAX_FIELD_SECTION_SIZE))
                // Then
                .isInstanceOfSatisfying(ConnectionError.class, error ->
                        assertThat(error.getHttp3ErrorCode()).isEqualTo(Http3ConnectionImpl.H3_FRAME_UNEXPECTED));
    }

    @Test
    void tooManyUnknownFramesBeforeHeadersFrameShouldLeadToConnectionError() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "GET", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        ByteArrayOutputStream requestData = new ByteArrayOutputStream();
        for (int i = 0; i < Http3ConnectionImpl.MAX_UNKNOWN_FRAMES_BEFORE_HEADERS + 1; i++) {
            requestData.write(new byte[] { 0x21, 0x00 });
        }
        requestData.write(fakeHeadersFrameData());
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(requestData.toByteArray()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        QuicConnection quicConnection = (QuicConnection) new FieldReader(http3Connection, Http3ConnectionImpl.class, "quicConnection").read();
        verify(quicConnection).close(Http3ConnectionImpl.H3_EXCESSIVE_LOAD, null);
        verify(handler, never()).handleRequest(any(), any());
    }
    //endregion

    //region request correctness
    @Test
    void whenMandatoryPseudoHeaderMethodIsMissingResetStreamShouldBeCalled() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":scheme", "https",":authority", "www.example.com:443", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream).resetStream(anyLong());
    }

    @Test
    void whenMandatoryPseudoHeaderSchemeIsMissingResetStreamShouldBeCalled() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "GET",":authority", "www.example.com:443", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream).resetStream(anyLong());
    }

    @Test
    void whenMandatoryPseudoHeaderPathIsMissingResetStreamShouldBeCalled() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "GET", ":scheme", "https", ":authority", "example.com"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream).resetStream(anyLong());
    }

    @Test
    void validPathValuesShouldBeAccepted() {
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/index.html", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/a/b/c/", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/a//b", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/search?q=flupke&lang=en", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/?a=/b?c", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/hello%20world", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/user@host:8080/~me;v=1,2!$'()*+", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/*", "GET")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("*", "OPTIONS")).isTrue();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/index.html", "OPTIONS")).isTrue();
    }

    @Test
    void invalidPathValuesShouldBeRejected() {
        assertThat(Http3ServerConnectionImpl.isValidPathFor("", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("index.html", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("urn:foo", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("https://example.com/", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("//example.com/index.html", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("///index.html", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("?q=flupke", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/hello world", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/index.html#section", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/%2", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/%zz", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/a\u0000b", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("/caf\u00e9", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("*", "GET")).isFalse();
        assertThat(Http3ServerConnectionImpl.isValidPathFor("*", "POST")).isFalse();
    }

    @Test
    void whenPathIsInvalidResetStreamShouldBeCalled() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "GET", ":scheme", "https", ":authority", "example.com", ":path", "index.html"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream).resetStream(anyLong());
        verify(handler, never()).handleRequest(any(), any());
    }

    @Test
    void whenPseudoHeaderAuthorityIsMissingResetStreamShouldBeCalled() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "GET", ":scheme", "https", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream).resetStream(anyLong());
    }

    @Test
    void whenPseudoHeaderAuthorityIsMissingButHostHeaderIsPresentResetStreamShouldNotBeCalled() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of("Host","example.com", ":method", "GET", ":scheme", "https", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream, never()).resetStream(anyLong());
    }

    @Test
    void whenPseudoHeaderAuthorityIsMissingForConnectMethodResetStreamShouldBeCalled() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT"))
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream).resetStream(anyLong());
    }

    @Test
    void whenDataFrameIsShorterThanIndicatedConnectionErrorIsThrown() throws Exception {
        // Given
        HttpRequestHandler handler = (request, response) -> {
            request.body().readAllBytes();
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        byte dataFrameLength = 0x39;
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(new byte[] { FRAME_TYPE_DATA, dataFrameLength, 0x62, 0x6f, 0x64, 0x79 }).build();

        // When
        assertThatThrownBy(() ->
                http3Connection.handleHttpRequest(new HeadersFrame(":method", "GET", ":path", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder()))
                // Then
                .isInstanceOf(ConnectionError.class)
                .hasMessageContaining("262");
    }

    @Test
    void whenDataFrameIsShorterThanIndicatedSingleReadShouldThrowConnectionError() throws Exception {
        // Given
        HttpRequestHandler handler = (request, response) -> {
            int read;
            do {
                read = request.body().read();
            } while (read != -1);
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        byte dataFrameLength = 0x39;
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(new byte[] { FRAME_TYPE_DATA, dataFrameLength, 0x62, 0x6f, 0x64, 0x79 }).build();

        // When
        assertThatThrownBy(() ->
                http3Connection.handleHttpRequest(new HeadersFrame(":method", "GET", ":path", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder()))
                // Then
                .isInstanceOf(ConnectionError.class)
                .hasMessageContaining("262");
    }

    @Test
    void whenDataFrameIsIncompleteConnectionErrorIsThrown() throws Exception {
        // Given
        HttpRequestHandler handler = (request, response) -> {
            request.body().readAllBytes();
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        byte[] invalidVarInt = new byte[] { 0x40 };
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(invalidVarInt).build();

        // When
        assertThatThrownBy(() ->
                http3Connection.handleHttpRequest(new HeadersFrame(":method", "GET", ":path", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder()))
                // Then
                .isInstanceOf(ConnectionError.class)
                .hasMessageContaining("262");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "02 00  00 04 626f6479",                // before first data frame
            "00 02 626f  06 00  00 02 6479",        // between data frames
            "00 04 626f6479  08 00",                // after last data frame
            "00 04 626f6479  01 00  09 00"          // after trailing headers frame
    })
    void frameTypeReservedBecauseItWasUsedInHttp2InRequestBodyShouldLeadToConnectionError(String frames) throws Exception {
        // Given
        HttpRequestHandler handler = (request, response) -> {
            request.body().readAllBytes();
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(ByteUtils.hexToBytes(frames)).build();

        // When
        assertThatThrownBy(() ->
                http3Connection.handleHttpRequest(new HeadersFrame(":method", "POST", ":path", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder()))
                // Then
                .isInstanceOfSatisfying(ConnectionError.class, error ->
                        assertThat(error.getHttp3ErrorCode()).isEqualTo(Http3ConnectionImpl.H3_FRAME_UNEXPECTED));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "21 00  00 04 626f6479",                  // before first data frame
            "00 04 626f6479  4138 03 010203",         // after last data frame
            "00 04 626f6479  21 00  01 00",           // between last data frame and trailing headers frame
            "00 04 626f6479  01 00  4157 00",         // after trailing headers frame
            "00 04 626f6479  01 00  4157 00  21 00"   // multiple after trailing headers frame
    })
    void unknownFramesAnywhereInRequestBodyShouldBeIgnored(String frames) throws Exception {
        // Given
        AtomicReference<String> bodyContent = new AtomicReference<>();
        HttpRequestHandler handler = (request, response) -> {
            bodyContent.set(new String(request.body().readAllBytes()));
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(ByteUtils.hexToBytes(frames)).build();

        // When
        http3Connection.handleHttpRequest(new HeadersFrame(":method", "POST", ":path", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder());

        // Then
        assertThat(bodyContent.get()).isEqualTo("body");
        QuicConnection quicConnection = (QuicConnection) new FieldReader(http3Connection, Http3ConnectionImpl.class, "quicConnection").read();
        verify(quicConnection, never()).close(anyLong(), any());
    }

    @Test
    void unknownFramesInRequestWithoutDataFramesShouldBeIgnored() throws Exception {
        // Given
        AtomicReference<String> bodyContent = new AtomicReference<>();
        HttpRequestHandler handler = (request, response) -> {
            bodyContent.set(new String(request.body().readAllBytes()));
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(ByteUtils.hexToBytes("21 00  4138 03 010203")).build();

        // When
        http3Connection.handleHttpRequest(new HeadersFrame(":method", "POST", ":path", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder());

        // Then
        assertThat(bodyContent.get()).isEmpty();
        QuicConnection quicConnection = (QuicConnection) new FieldReader(http3Connection, Http3ConnectionImpl.class, "quicConnection").read();
        verify(quicConnection, never()).close(anyLong(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "00 04 626f6479  21 05 010203",          // payload of unknown frame truncated
            "00 04 626f6479  21",                    // length of unknown frame missing
            "00 04 626f6479  ee68bc",                // type of unknown frame truncated
            "21 05 010203",                          // request without data frames
            "00 04 626f6479  01 00  21 05 0102"      // after trailing headers frame
    })
    void truncatedUnknownFrameAtEndOfRequestBodyShouldLeadToConnectionError(String frames) throws Exception {
        // Given
        HttpRequestHandler handler = (request, response) -> {
            request.body().readAllBytes();
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHandler(handler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(ByteUtils.hexToBytes(frames)).build();

        // When
        assertThatThrownBy(() ->
                http3Connection.handleHttpRequest(new HeadersFrame(":method", "POST", ":path", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder()))
                // Then
                .isInstanceOfSatisfying(ConnectionError.class, error ->
                        assertThat(error.getHttp3ErrorCode()).isEqualTo(Http3ConnectionImpl.H3_FRAME_ERROR));
    }

    @Test
    void afterReadingRequestStreamItShouldBeClosed() throws Exception {
        // Given
        HttpRequestHandler handler = (request, response) -> {
            request.body().readAllBytes();
            response.setStatus(200);
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "POST", ":scheme", "https", ":authority", "example.com", ":path", "/index.html"))
                .withHandler(handler)
                .buildServerConnection();

        QuicStream requestResponseStream = mock(QuicStream.class);
        InputStream emptyInputStream = mock(InputStream.class);
        when(emptyInputStream.read()).thenReturn(-1);
        when(requestResponseStream.getInputStream()).thenReturn(emptyInputStream);
        when(requestResponseStream.getOutputStream()).thenReturn(mock(OutputStream.class));

        // When
        http3Connection.handleHttpRequest(new HeadersFrame(":method", "GET", ":path", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder());

        // Then
        verify(requestResponseStream.getInputStream()).close();
    }
    //endregion

    //region response handling
    @Test
    void statusReturnedByHandlerIsWrittenToHeadersFrame() throws Exception {
        // Given
        HttpRequestHandler handler = new HttpRequestHandler() {
            @Override
            public void handleRequest(HttpServerRequest request, HttpServerResponse response) {
                response.setStatus(201);
            }
        };
        Http3ServerConnectionImpl http3Connection = new Http3ServerConnectionImpl(createMockQuicConnection(), handler, false, executor, emptyMap());

        // When
        HeadersFrame requestHeadersFrame = createHeadersFrame("GET", new URI("https://www.example.com/index.html"));

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        QuicStream stream = new QuicStreamBuilder().withOutputStream(output).build();
        http3Connection.handleHttpRequest(requestHeadersFrame, stream, noOpEncoderDecoderBuilder.encoder());

        // Then
        HeadersFrame responseHeadersFrame = new HeadersFrame().parsePayload(output.toByteArray(), noOpEncoderDecoderBuilder.decoder(), MAX_FIELD_SECTION_SIZE);
        assertThat(responseHeadersFrame.getPseudoHeader(":status")).isEqualTo("201");
    }

    @Test
    void responseWrittenByHandlerIsWrittenToQuicStream() throws Exception {
        // Given
        HttpRequestHandler handler = new HttpRequestHandler() {
            @Override
            public void handleRequest(HttpServerRequest request, HttpServerResponse response) throws IOException {
                response.setStatus(201);
                response.getOutputStream().write("Hello World!".getBytes());
            }
        };

        Http3ServerConnectionImpl http3Connection = new Http3ServerConnectionImpl(createMockQuicConnection(), handler, false, executor, emptyMap());

        // When
        HeadersFrame requestHeadersFrame = new HeadersFrame();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        QuicStream stream = new QuicStreamBuilder().withOutputStream(output).build();
        http3Connection.handleHttpRequest(requestHeadersFrame, stream, noOpEncoderDecoderBuilder.encoder());

        // Then
        ByteBuffer response = ByteBuffer.wrap(output.toByteArray());
        response.get(); // Skip headers frame type
        int headerFrameLength = response.get(); // Skip headers frame length (dummy value because of no-op encoder)
        // Strip of header frame (two bytes: header type and header length (== 0), because of dummy encoder)
        byte[] dataBytes = Arrays.copyOfRange(output.toByteArray(), headerFrameLength + 2, output.toByteArray().length);
        assertThat(dataBytes.length).isEqualTo(14); // DATA frame type + length + payload
        assertThat(dataBytes).startsWith(0x00, 12); // DATA frame type and length
        byte[] dataInDataFrame = Arrays.copyOfRange(dataBytes, 2, dataBytes.length);// DATA frame payload
        assertThat(dataInDataFrame).isEqualTo("Hello World!".getBytes());
    }

    @Test
    void statusShouldAlwaysBeSetEvenWhenHandlerDoesNot() throws Exception {
        // Given
        HttpRequestHandler handler = (req, resp) -> {};
        Http3ServerConnectionImpl http3Connection = new Http3ServerConnectionImpl(createMockQuicConnection(), handler, false, executor, emptyMap());

        // When
        HeadersFrame requestHeadersFrame = new HeadersFrame();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        QuicStream stream = new QuicStreamBuilder().withOutputStream(output).build();
        CapturingEncoder encoder = new CapturingEncoder();
        http3Connection.handleHttpRequest(requestHeadersFrame, stream, encoder);

        // Then
        assertThat(encoder.getCapturedHeaders()).containsKey(":status").containsValue("500");
    }
    //endregion

    //region request limits
    @Test
    void requestDataLargerThanMaxIsNotAccepted() throws Exception {
        // Given
        long maxHeaderSize = Long.MAX_VALUE;
        long maxDataSize = 2500;
        HttpRequestHandler httpRequestHandler = (req, resp) -> {
            req.body().readAllBytes();
        };
        Http3ServerConnectionImpl http3Connection = new Http3ServerConnectionImpl(createMockQuicConnection(), httpRequestHandler, maxHeaderSize, maxDataSize, false, executor, emptyMap());
        byte[] rawData = new byte[10000];
        rawData[0] = FRAME_TYPE_DATA;
        rawData[1] = 0x44; // 0x44ff == 1279
        rawData[2] = (byte) 0xff;
        rawData[3 + 1279 + 0] = FRAME_TYPE_DATA;
        rawData[3 + 1279 + 1] = 0x44; // 0x44ff == 1279
        rawData[3 + 1279 + 2] = (byte) 0xff;

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(rawData)
                .withOutputStream(output)
                .build();

        // When
        http3Connection.handleHttpRequest(createHeadersFrame("GET", "/"), requestResponseStream, noOpEncoderDecoderBuilder.encoder());

        // Then
        HeadersFrame responseHeadersFrame = new HeadersFrame().parsePayload(output.toByteArray(), noOpEncoderDecoderBuilder.decoder(), MAX_FIELD_SECTION_SIZE);
        assertThat(responseHeadersFrame.getPseudoHeader(":status")).isEqualTo("413");
    }

    @Test
    void requestHeadersLargerThanMaxIsNotAccepted() throws Exception {
        // Given
        long maxHeaderSize = 1000;
        long maxDataSize = Long.MAX_VALUE;
        Http3ServerConnectionImpl http3Connection = new Http3ServerConnectionImpl(createMockQuicConnection(), mock(HttpRequestHandler.class), maxHeaderSize, maxDataSize, false, executor, emptyMap());
        setEncoder(http3Connection, noOpEncoderDecoderBuilder.encoder());
        HeadersFrame largeHeaders = new HeadersFrame("superlarge", "*".repeat(1000));

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(largeHeaders.toBytes(noOpEncoderDecoderBuilder.encoder()))
                .withOutputStream(output)
                .build();

        // When
        http3Connection.handleStandardRequestResponseStream(requestResponseStream);

        // Then
        HeadersFrame responseHeadersFrame = new HeadersFrame().parsePayload(output.toByteArray(), noOpEncoderDecoderBuilder.decoder(), MAX_FIELD_SECTION_SIZE);
        assertThat(responseHeadersFrame.getPseudoHeader(":status")).isEqualTo("431");
    }

    @Test
    void requestHeadersThatDecompressToMoreThanMaxAreNotAccepted() throws Exception {
        // Given
        long maxHeaderSize = 1024;
        long maxDataSize = Long.MAX_VALUE;
        Http3ServerConnectionImpl http3Connection = new Http3ServerConnectionImpl(createMockQuicConnection(), mock(HttpRequestHandler.class), maxHeaderSize, maxDataSize, false, executor, emptyMap());
        setEncoder(http3Connection, noOpEncoderDecoderBuilder.encoder());
        // Mocked decoder expands a tiny headers frame into a field section larger than the max header size
        Decoder qpackDecoder = mock(Decoder.class);
        when(qpackDecoder.decodeStream(any(InputStream.class))).thenReturn(List.of(
                new AbstractMap.SimpleEntry<>(":method", "GET"),
                new AbstractMap.SimpleEntry<>(":scheme", "https"),
                new AbstractMap.SimpleEntry<>(":path", "/"),
                new AbstractMap.SimpleEntry<>(":authority", "example.com"),
                new AbstractMap.SimpleEntry<>("superlarge", "*".repeat(900))
        ));
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("qpackDecoder"), qpackDecoder);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(new byte[] { 0x01, 0x01, 0x00 })  // Headers frame with 1 byte payload
                .withOutputStream(output)
                .build();

        // When
        http3Connection.handleStandardRequestResponseStream(requestResponseStream);

        // Then
        HeadersFrame responseHeadersFrame = new HeadersFrame().parsePayload(output.toByteArray(), noOpEncoderDecoderBuilder.decoder(), MAX_FIELD_SECTION_SIZE);
        assertThat(responseHeadersFrame.getPseudoHeader(":status")).isEqualTo("431");
    }

    @Test
    void requestThatIsAbortedWithErrorDiscardsStream() throws Exception {
        // Given
        long maxHeaderSize = 1000;
        long maxDataSize = Long.MAX_VALUE;
        Http3ServerConnectionImpl http3Connection = new Http3ServerConnectionImpl(createMockQuicConnection(), mock(HttpRequestHandler.class), maxHeaderSize, maxDataSize, false, executor, emptyMap());

        HeadersFrame largeHeaders = new HeadersFrame("superlarge", "*".repeat(1000));
        byte[] data = largeHeaders.toBytes(Encoder.newBuilder().build());

        // When
        QuicStream quicStream = new QuicStreamBuilder()
                .withInputData(data)
                .withOutputStream(new ByteArrayOutputStream())
                .build();
        http3Connection.handleBidirectionalStream(quicStream);

        // Then
        verify(quicStream).abortReading(anyLong());
    }
    //endregion

    //region CONNECT method
    @Test
    void methodConnectShouldReturnStatus501() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        CapturingEncoder encoder = new CapturingEncoder();
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":authority", "example.com"))
                .withHandler(handler)
                .withEncoder(encoder)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(encoder.getCapturedHeaders().get(":status")).isEqualTo("501");
    }

    @Test
    void extendedConnectWithUnsupportProtocolShouldReturnStatus501() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        CapturingEncoder encoder = new CapturingEncoder();
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "websockets", ":authority", "example.com"))
                .withHandler(handler)
                .withEncoder(encoder)
                .buildServerConnection();
        OutputStream outputStream = mock(OutputStream.class);
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(fakeHeadersFrameData())
                .withOutputStream(outputStream)
                .build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(encoder.getCapturedHeaders().get(":status")).isEqualTo("501");
        verify(outputStream).close();
    }

    @Test
    void extendedConnectWithoutPathShouldResetStream() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerExtension extensionHandler = mock(Http3ServerExtension.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT",
                        ":protocol", "webtransport",
                        ":scheme", "https",
                        ":authority", "example.com"))
                .withHandler(handler)
                .withExtensionHandler("webtransport", http3ServerConnection -> extensionHandler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream).resetStream(anyLong());
        verify(extensionHandler, never()).handleExtendedConnect(any(), any(), any(), any(), any(), any());
    }

    @Test
    void extendedConnectWithOpaqueUriAsPathShouldResetStream() throws Exception {
        // Given
        HttpRequestHandler handler = mock(HttpRequestHandler.class);
        Http3ServerExtension extensionHandler = mock(Http3ServerExtension.class);
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT",
                        ":protocol", "webtransport",
                        ":scheme", "https",
                        ":authority", "example.com",
                        ":path", "urn:foo"))
                .withHandler(handler)
                .withExtensionHandler("webtransport", http3ServerConnection -> extensionHandler)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestResponseStream).resetStream(anyLong());
        verify(extensionHandler, never()).handleExtendedConnect(any(), any(), any(), any(), any(), any());
    }

    @Test
    void extendedConnectShouldNotCloseRequestStream() throws Exception {
        // Given
        Http3ServerExtension extensionHandler = mock(Http3ServerExtension.class);
        doAnswer(new StatusCallbackAnswer(200))
                .when(extensionHandler).handleExtendedConnect(any(HttpHeaders.class), anyString(), anyString(), anyString(), any(BiConsumer.class), any(HttpStream.class));
        Http3ServerExtensionFactory extensionFactory = http3ServerConnection -> extensionHandler;

        CapturingEncoder encoder = new CapturingEncoder();
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "websockets", ":authority", "example.com", ":path", "/"))
                .withExtensionHandler("websockets", extensionFactory)
                .withHandler(((req, resp) -> resp.setStatus(200)))
                .withEncoder(encoder)
                .buildServerConnection();
        OutputStream outputStream = mock(OutputStream.class);
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(fakeHeadersFrameData())
                .withOutputStream(outputStream)
                .build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(encoder.getCapturedHeaders().get(":status")).isEqualTo("200");
        verify(outputStream, never()).close();
    }

    @Test
    void extendedConnectShouldSucceedWhenRequestHandlerDoesReturn2xx() throws Exception {
        // Given
        HttpRequestHandler handler = (req, resp) -> resp.setStatus(200);
        AtomicBoolean extensionCalled = new AtomicBoolean(false);
        Http3ServerExtension extensionHandler = new Http3ServerExtension() {
            @Override
            public void handleExtendedConnect(HttpHeaders headers, String protocol, String authority, String pathAndQuery, BiConsumer<Integer, Map<String, List<String>>> statusCallback, HttpStream requestResponseStream) {
                extensionCalled.set(true);
                statusCallback.accept(200, Map.of());
            }
        };

        CapturingEncoder encoder = new CapturingEncoder();
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "websockets", ":authority", "example.com", ":path", "/"))
                .withHandler(handler)
                .withEncoder(encoder)
                .withExtensionHandler("websockets", http3ServerConnection -> extensionHandler)
                .buildServerConnection();
        OutputStream outputStream = mock(OutputStream.class);
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(fakeHeadersFrameData())
                .withOutputStream(outputStream)
                .build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(encoder.getCapturedHeaders().get(":status")).isEqualTo("200");
        assertThat(extensionCalled.get()).isTrue();
    }

    @Test
    void extendedConnectShouldReturnHeadersProvidedByExtension() throws Exception {
        // Given
        Map<String, List<String>> expectedHeaders = Map.of(
                "Sec-WebSocket-Protocol", List.of("chat"),
                "Sec-WebSocket-Extensions", List.of("permessage-deflate")
        );

        Http3ServerExtension extensionHandler = (headers, protocol, authority, pathAndQuery, statusCallback, requestResponseStream)
                -> statusCallback.accept(200, expectedHeaders);
        Http3ServerExtensionFactory extensionFactory = http3ServerConnection -> extensionHandler;

        CapturingEncoder encoder = new CapturingEncoder();
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "websockets", ":authority", "example.com", ":path", "/"))
                .withExtensionHandler("websockets", extensionFactory)
                .withHandler(((req, resp) -> resp.setStatus(200)))
                .withEncoder(encoder)
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(fakeHeadersFrameData())
                .build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(encoder.getCapturedHeaders().get("sec-websocket-protocol")).isEqualTo("chat");
        assertThat(encoder.getCapturedHeaders().get("sec-websocket-extensions")).isEqualTo("permessage-deflate");
    }

    @Test
    void extendedConnectShouldSucceedWhenRequestHandlerDoesNotSetStatus() throws Exception {
        // Given
        HttpRequestHandler requestHandler = mock(HttpRequestHandler.class);
        AtomicBoolean extensionCalled = new AtomicBoolean(false);
        Http3ServerExtension extensionHandler = new Http3ServerExtension() {
            @Override
            public void handleExtendedConnect(HttpHeaders headers, String protocol, String authority, String pathAndQuery, BiConsumer<Integer, Map<String, List<String>>> statusCallback, HttpStream requestResponseStream) {
                extensionCalled.set(true);
                statusCallback.accept(200, Map.of());
            }
        };

        CapturingEncoder encoder = new CapturingEncoder();
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "websockets", ":authority", "example.com", ":path", "/"))
                .withHandler(requestHandler)
                .withEncoder(encoder)
                .withExtensionHandler("websockets", http3ServerConnection -> extensionHandler)
                .buildServerConnection();
        OutputStream outputStream = mock(OutputStream.class);
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(fakeHeadersFrameData())
                .withOutputStream(outputStream)
                .build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(requestHandler).handleRequest(any(HttpServerRequest.class), any(HttpServerResponse.class));
        assertThat(encoder.getCapturedHeaders().get(":status")).isEqualTo("200");
        assertThat(extensionCalled.get()).isTrue();
    }

    @Test
    void extendedConnectShouldFailWhenRequestHandlerDoesNotReturn2xx() throws Exception {
        // Given
        HttpRequestHandler handler = (req, resp) -> resp.setStatus(403);
        Http3ServerExtension extensionHandler = mock(Http3ServerExtension.class);

        CapturingEncoder encoder = new CapturingEncoder();
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "websockets", ":authority", "example.com"))
                .withHandler(handler)
                .withEncoder(encoder)
                .withExtensionHandler("websockets", http3ServerConnection -> extensionHandler)
                .buildServerConnection();
        OutputStream outputStream = mock(OutputStream.class);
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(fakeHeadersFrameData())
                .withOutputStream(outputStream)
                .build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(encoder.getCapturedHeaders().get(":status")).isEqualTo("403");
        verify(outputStream).close();
        verify(extensionHandler, never()).handleExtendedConnect(any(HttpHeaders.class), anyString(), anyString(), anyString(), any(BiConsumer.class), any(HttpStream.class));
    }

    @Test
    void frameOfKnownTypeOtherThanDataOnExtendedConnectStreamShouldLeadToConnectionError() throws Exception {
        // Given
        AtomicReference<IOException> readError = new AtomicReference<>();
        Http3ServerExtension extensionHandler = (headers, protocol, authority, pathAndQuery, statusCallback, requestResponseStream) -> {
            statusCallback.accept(200, Map.of());
            try {
                requestResponseStream.getInputStream().readAllBytes();
            }
            catch (IOException e) {
                readError.set(e);
            }
        };
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "webtransport", ":scheme", "https", ":authority", "example.com", ":path", "/"))
                .withHandler((req, resp) -> resp.setStatus(200))
                .withExtensionHandler("webtransport", http3ServerConnection -> extensionHandler)
                .buildServerConnection();

        ByteArrayOutputStream requestData = new ByteArrayOutputStream();
        requestData.write(fakeHeadersFrameData());
        //                                    Data         Settings Data
        requestData.write(ByteUtils.hexToBytes("00 03 616263 04 00    00 03 646566"));
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(requestData.toByteArray()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(readError.get()).isInstanceOf(ProtocolException.class);
        QuicConnection quicConnection = (QuicConnection) new FieldReader(http3Connection, Http3ConnectionImpl.class, "quicConnection").read();
        verify(quicConnection).close(Http3ConnectionImpl.H3_FRAME_UNEXPECTED, null);
    }

    @Test
    void serverShouldSendEnableConnectProtocolSetting() throws Exception {
        // Given
        ByteArrayOutputStream controlStreamOutput = new ByteArrayOutputStream();
        HttpConnectionBuilder builder = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "websockets", ":authority", "example.com"))
                .withControlStreamOutputSentTo(controlStreamOutput);

        // When
        Http3ServerConnectionImpl http3Connection = builder.buildServerConnection();

        // Then
        assertThat(controlStreamOutput.toByteArray()).isEqualTo(new byte[] {
                0x00,  // type: control stream
                0x04,  // frame type: SETTINGS
                0x06,  // payload length
                // frame payload
                0x01,  // identifier: SETTINGS_QPACK_MAX_TABLE_CAPACITY
                0,     // value
                0x07,  // identifier: SETTINGS_QPACK_BLOCKED_STREAMS
                0,     // value
                0x08,  // identifier: SETTINGS_ENABLE_CONNECT_PROTOCOL
                1      // value
        });
    }
    //endregion

    //region HTTP/3 extensions
    @Test
    void http3serverExtensionIsCalledWhenRegisteredProperly() throws Exception {
        // Given
        Http3ServerExtension extensionHandler = mock(Http3ServerExtension.class);
        doAnswer(new StatusCallbackAnswer(200))
                .when(extensionHandler).handleExtendedConnect(any(HttpHeaders.class), anyString(), anyString(), anyString(), any(BiConsumer.class), any(HttpStream.class));
        Http3ServerExtensionFactory extensionFactory = http3ServerConnection -> extensionHandler;

        CapturingEncoder encoder = new CapturingEncoder();
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "webtransport", ":authority", "example.com", ":path", "/"))
                .withEncoder(encoder)
                .withExtensionHandler("webtransport", extensionFactory)
                .withHandler(((req, resp) -> resp.setStatus(200)))
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(extensionHandler).handleExtendedConnect(
                any(HttpHeaders.class),
                argThat(p -> p.equals("webtransport")),
                argThat(a -> a.equals("example.com")),
                argThat(p -> p.equals("/")),
                any(BiConsumer.class),
                any(HttpStream.class));
        assertThat(encoder.getCapturedHeaders().get(":status")).isEqualTo("200");
    }

    @Test
    void whenExtensionReturns404ConnectStreamShouldBeClosed() throws Exception {
        // Given
        Http3ServerExtension extensionHandler = mock(Http3ServerExtension.class);
        doAnswer(new StatusCallbackAnswer(404))
                .when(extensionHandler).handleExtendedConnect(any(HttpHeaders.class), anyString(), anyString(), anyString(), any(BiConsumer.class), any(HttpStream.class));
        Http3ServerExtensionFactory extensionFactory = http3ServerConnection -> extensionHandler;

        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "webtransport", ":authority", "example.com", ":path", "/"))
                .withEncoder(noOpEncoderDecoderBuilder.encoder())
                .withExtensionHandler("webtransport", extensionFactory)
                .buildServerConnection();
        OutputStream outputStream = mock(OutputStream.class);
        QuicStream requestResponseStream = new QuicStreamBuilder()
                .withInputData(fakeHeadersFrameData())
                .withOutputStream(outputStream)
                .build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        verify(outputStream).close();
    }

    @Test
    void whenExtensionAccessesStreamBeforeSettingStatusExceptionShouldBeThrown() throws Exception {
        // Given
        AtomicReference<Exception> exceptionHolder = new AtomicReference<>();

        Http3ServerExtension extensionHandler = new Http3ServerExtension() {
            @Override
            public void handleExtendedConnect(HttpHeaders headers, String protocol, String authority, String path, BiConsumer<Integer, Map<String, List<String>>> statusCallback, HttpStream stream) {
                // Accessing the stream before setting the status
                try {
                    stream.getOutputStream().write("This should not be allowed".getBytes());
                }
                catch (Exception e) {
                    exceptionHolder.set(e);
                }
            }
        };

        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .withHeaders(Map.of(":method", "CONNECT", ":protocol", "webtransport", ":authority", "example.com", ":path", "/"))
                .withEncoder(noOpEncoderDecoderBuilder.encoder())
                .withExtensionHandler("webtransport", http3ServerConnection -> extensionHandler)
                .withHandler(((req, resp) -> resp.setStatus(200)))
                .buildServerConnection();
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(fakeHeadersFrameData()).build();

        // When
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        assertThat(exceptionHolder.get()).isNotNull();
    }

    @Test
    void whenExtensionHandlerForBidirectionalStreamsIsRegisteredItShouldBeCalled() throws Exception {
        // Given
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder()
                .buildServerConnection();
        Consumer<HttpStream> handler = mock(Consumer.class);
        http3Connection.registerBidirectionalStreamHandler(0x3e, handler);

        // When
        byte[] input = new byte[] { 0x3e, (byte) 0xca, (byte) 0xfe };
        QuicStream requestResponseStream = new QuicStreamBuilder().withInputData(input).build();
        http3Connection.handleBidirectionalStream(requestResponseStream);

        // Then
        ArgumentCaptor<HttpStream> streamArgumentCaptor = ArgumentCaptor.forClass(HttpStream.class);
        verify(handler).accept(streamArgumentCaptor.capture());
        assertThat(streamArgumentCaptor.getValue().getInputStream().readAllBytes()).isEqualTo(new byte[] { 0x3e, (byte) 0xca, (byte) 0xfe });
    }

    @Test
    void extensionSpecificSettingShouldBeSendInHttp3SettingsFrame() throws Exception {
        // Given
        ByteArrayOutputStream controlStreamOutput = new ByteArrayOutputStream();
        HttpConnectionBuilder builder = new HttpConnectionBuilder()
                .withExtensionHandler("webtransport", new WebTransportExtensionFactory())
                .withControlStreamOutputSentTo(controlStreamOutput);

        // When
        Http3ServerConnectionImpl http3ServerConnection = builder.buildServerConnection();

        // Then
        ByteBuffer serializedSettingsFrame = ByteBuffer.wrap(controlStreamOutput.toByteArray());
        serializedSettingsFrame.get(); // skip first byte (type)
        SettingsFrame settingsFrame = new SettingsFrame().parsePayload(serializedSettingsFrame);
        assertThat(settingsFrame.getParameter(0x14e9cd29L)).isEqualTo(1L);
    }
    //endregion

    //region error handling
    @Test
    void whenHandlingIncomingStreamFailsUnexpectedlyStreamShouldBeAbortedInBothDirections() throws Exception {
        // Given
        Http3ServerConnectionImpl http3Connection = new HttpConnectionBuilder().buildServerConnection();
        http3Connection.registerBidirectionalStreamHandler(0x3e, stream -> { throw new IllegalStateException("bug in handler"); });
        QuicStream quicStream = new QuicStreamBuilder().withInputData(new byte[] { 0x3e, (byte) 0xca, (byte) 0xfe }).build();

        // When
        http3Connection.acceptPeerInitiatedStream(quicStream);

        // Then
        verify(quicStream, timeout(1000)).abortReading(Http3ConnectionImpl.H3_INTERNAL_ERROR);
        verify(quicStream, timeout(1000)).resetStream(Http3ConnectionImpl.H3_INTERNAL_ERROR);
    }
    //endregion

    //region helper methods
    private byte[] fakeHeadersFrameData() {
        return new byte[] {
                0x01,
                0x02,
                (byte) 0xfa,
                0x1e
        };
    }

    private HeadersFrame createHeadersFrame(String method, URI uri) {
        HeadersFrame headersFrame = new HeadersFrame(null, Map.of(
                ":method", method,
                ":authority", uri.getHost() + ":" + uri.getPort(),
                ":path", uri.getPath()
        ));
        return headersFrame;
    }

    private HeadersFrame createHeadersFrame(String method, String path) {
        HeadersFrame headersFrame = new HeadersFrame(null, Map.of(
                ":method", method,
                ":authority", "www.example.com:443",
                ":path", path
        ));
        return headersFrame;
    }

    private QuicConnection createMockQuicConnection() throws Exception {
        ServerConnection connection = mock(ServerConnection.class);
        QuicStream stream = mock(QuicStream.class);
        when(connection.createStream(false)).thenReturn(stream);
        when(stream.getOutputStream()).thenReturn(new ByteArrayOutputStream());
        return connection;
    }

    private void setEncoder(Http3ServerConnectionImpl http3Connection, Encoder encoder) {
        FieldSetter.setField(http3Connection, "encoder", encoder);
    }

    private static class StatusCallbackAnswer implements Answer<Void> {
        final int status;

        public StatusCallbackAnswer(int status) {
            this.status = status;
        }

        public Void answer(InvocationOnMock invocation) {
            BiConsumer statusCallback = (BiConsumer) invocation.getArguments()[4];
            statusCallback.accept(status, Map.of());
            return null;
        }
    }
    //endregion
}