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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.generic.VariableLengthInteger;
import tech.kwik.flupke.Http3ClientConnection;
import tech.kwik.flupke.HttpError;
import tech.kwik.flupke.HttpStream;
import tech.kwik.flupke.test.ByteUtils;
import tech.kwik.flupke.test.FieldReader;
import tech.kwik.flupke.test.FieldSetter;
import tech.kwik.flupke.test.Http3ClientConnectionBuilder;
import tech.kwik.qpack.Decoder;
import tech.kwik.qpack.Encoder;

import java.io.*;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static java.util.Collections.emptyMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;
import static tech.kwik.flupke.impl.Http3ConnectionImpl.*;
import static tech.kwik.flupke.impl.SettingsFrame.SETTINGS_ENABLE_CONNECT_PROTOCOL;
import static tech.kwik.flupke.impl.SettingsFrame.SETTINGS_MAX_FIELD_SECTION_SIZE;


public class Http3ClientConnectionImplTest {

    private List<Map.Entry<String, String>> mockEncoderCompressedHeaders = new ArrayList<>();
    private QuicClientConnection quicConnection;
    // The stream mock created by the last call to mockQuicConnectionWithBlockingResponse.
    private QuicStream blockingStreamMock;

    // An empty headers that is used in combination with the mockQuicConnectionWithStreams method.
    private byte[] MOCK_HEADER = new byte[] {
            // Partial response for Headers frame, to model aborted stream
            0x01, // type Headers Frame
            0x00, // payload length
    };

    //region request correctness
    @Test
    public void requestShouldContainCompulsaryPseudoHeaders() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost",4433, new NoOpEncoder());
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);

        HttpRequest request = HttpRequest.newBuilder().uri(new URI("https://www.example.com")).build();
        http3Connection.send(request, HttpResponse.BodyHandlers.ofString());

        // Then
        assertThat(mockEncoderCompressedHeaders)
                .contains(entry(":method", "GET"))
                .contains(entry(":scheme", "https"))
                .contains(entry(":path", "/"))
                .contains(entry(":authority", "www.example.com:443"));
    }

    @Test
    public void pathAndQueryPartsOfUriShouldBeAddedToPathPseudoHeader() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost",4433, new NoOpEncoder());
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);

        // When
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("https://www.example.com/path/element?query=value&key=value")).build();
        http3Connection.send(request, HttpResponse.BodyHandlers.ofString());

        // Then
        assertThat(mockEncoderCompressedHeaders).contains(entry(":path", "/path/element?query=value&key=value"));
    }

    @Test
    public void headersFrameAuthorityHeaderShouldExcludeUserInfo() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost",4433, new NoOpEncoder());
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);

        // When
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://username:password@example.com:4433/index.html")).build();
        http3Connection.send(request, HttpResponse.BodyHandlers.ofString());

        // Then
        assertThat(mockEncoderCompressedHeaders).contains(entry(":authority", "example.com:4433"));
    }

    @Test
    public void postRequestEncodesRequestBodyInDataFrame() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[]{
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
        };
        ByteArrayOutputStream requestOutputStream = new ByteArrayOutputStream();
        mockQuicConnectionWithStreams(http3Connection, requestOutputStream, responseBytes);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(new URI("http://localhost"))
                .POST(HttpRequest.BodyPublishers.ofString("This is the request body."))
                .build();

        http3Connection.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(requestOutputStream.toByteArray()).endsWith("This is the request body.".getBytes());
    }
    //endregion

    //region settings frame
    @Test
    public void testServerSettingsFrameIsProcessed() throws IOException {
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost",4433);

        InputStream serverControlInputStream = new ByteArrayInputStream(new byte[]{
                0x00,  // type: control stream
                0x04,  // frame type: SETTINGS
                0x04,  // payload length
                // frame payload
                0x01,  // identifier: SETTINGS_QPACK_MAX_TABLE_CAPACITY
                32,    // value
                0x07,  // identifier: SETTINGS_QPACK_BLOCKED_STREAMS
                16     // value
        });

        QuicStream mockedServerControlStream = mock(QuicStream.class);
        when(mockedServerControlStream.isUnidirectional()).thenReturn(true);
        when(mockedServerControlStream.isBidirectional()).thenReturn(false);
        when(mockedServerControlStream.getInputStream()).thenReturn(serverControlInputStream);
        http3Connection.handleIncomingStream(mockedServerControlStream);

        assertThat(http3Connection.getServerQpackMaxTableCapacity()).isEqualTo(32);
        assertThat(http3Connection.getServerQpackBlockedStreams()).isEqualTo(16);
    }

    @Test
    public void testClientSendsSettingsFrameOnControlStream() throws Exception {
        Http3ClientConnection http3Connection = createConnectionWithMaxHeaderSizeProperty("0");
        byte[] controlStreamOutput = connectAndCaptureControlStreamOutput(http3Connection);

        assertThat(controlStreamOutput).isEqualTo(new byte[] {
                0x00,  // type: control stream
                0x04,  // frame type: SETTINGS
                0x04,  // payload length
                // frame payload
                0x01,  // identifier: SETTINGS_QPACK_MAX_TABLE_CAPACITY
                0,     // value
                0x07,  // identifier: SETTINGS_QPACK_BLOCKED_STREAMS
                0      // value
        });
    }

    @Test
    public void clientSendsDefaultMaxFieldSectionSizeSetting() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        SettingsFrame settingsFrame = connectAndCaptureSettingsFrame(http3Connection);

        assertThat(settingsFrame.getParameter(SETTINGS_MAX_FIELD_SECTION_SIZE))
                .isEqualTo((long) Http3ClientConnectionImpl.DEFAULT_MAX_RECEIVED_HEADER_SIZE);
    }

    @Test
    public void clientSendsMaxFieldSectionSizeSettingFromSystemProperty() throws Exception {
        Http3ClientConnection http3Connection = createConnectionWithMaxHeaderSizeProperty("1000");

        SettingsFrame settingsFrame = connectAndCaptureSettingsFrame(http3Connection);

        assertThat(settingsFrame.getParameter(SETTINGS_MAX_FIELD_SECTION_SIZE)).isEqualTo(1000L);
    }

    @Test
    public void clientDoesNotSendMaxFieldSectionSizeSettingWhenUnlimited() throws Exception {
        Http3ClientConnection http3Connection = createConnectionWithMaxHeaderSizeProperty("0");

        SettingsFrame settingsFrame = connectAndCaptureSettingsFrame(http3Connection);

        assertThat(settingsFrame.getParameter(SETTINGS_MAX_FIELD_SECTION_SIZE)).isNull();
    }

    private byte[] connectAndCaptureControlStreamOutput(Http3ClientConnection http3Connection) throws Exception {
        QuicClientConnection quicConnection = mock(QuicClientConnection.class);
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("quicConnection"), quicConnection);

        QuicStream quicStreamMock = mock(QuicStream.class);
        ByteArrayOutputStream controlStreamOutput = new ByteArrayOutputStream();
        when(quicStreamMock.getOutputStream()).thenReturn(controlStreamOutput);
        when(quicConnection.createStream(anyBoolean())).thenReturn(quicStreamMock);
        http3Connection.connect();
        return controlStreamOutput.toByteArray();
    }

    private SettingsFrame connectAndCaptureSettingsFrame(Http3ClientConnection http3Connection) throws Exception {
        ByteBuffer buffer = ByteBuffer.wrap(connectAndCaptureControlStreamOutput(http3Connection));
        assertThat(VariableLengthInteger.parseLong(buffer)).isEqualTo(0x00);  // stream type: control stream
        assertThat(VariableLengthInteger.parseLong(buffer)).isEqualTo(SettingsFrame.SETTINGS_FRAME_TYPE);
        int payloadLength = (int) VariableLengthInteger.parseLong(buffer);
        assertThat(buffer.remaining()).isEqualTo(payloadLength);
        return new SettingsFrame().parsePayload(buffer);
    }
    //endregion

    //region response handling
    @Test
    public void testReceiveHttpResponse() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length (payload omitted for the test, is covered by the mock decoder)
                // Complete response for Data frame
                0x00, // type Data Frame
                0x05, // payload length
                0x4e, // 'N'
                0x69, // 'i'
                0x63, // 'c'
                0x65, // 'e'
                0x21, // '!'
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = dummyRequest();

        HttpResponse<String> httpResponse = http3Connection.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(httpResponse.statusCode()).isEqualTo(200);
        assertThat(httpResponse.body()).isEqualTo("Nice!");
    }

    @Test
    public void receivingResponseWithInputStreamAndMultipleDataFramesShouldWork() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] frameDataLengthBytes = new byte[]{ 0x62, (byte) 0xc4 };  // Var-int encoded: 0x62c4 = 8900
        int dataPerFrame = VariableLengthInteger.parse(ByteBuffer.wrap(frameDataLengthBytes));
        int nrOfDataFrames = 2;
        byte[] responseBytes = new byte[2 + nrOfDataFrames * (3 + dataPerFrame)];
        // Partial response for Headers frame, the rest is covered by the mock decoder
        responseBytes[0] = 0x01; // type Headers Frame
        responseBytes[1] = 0x00; // payload length (payload omitted for the test, is covered by the mock decoder)
        // Complete response for 1st Data frame
        responseBytes[2] = 0x00; // type Data Frame
        responseBytes[3] = frameDataLengthBytes[0];
        responseBytes[4] = frameDataLengthBytes[1];
        int secondDataFrameStartIndex = 2 + 3 + dataPerFrame;
        Arrays.fill(responseBytes, 5, secondDataFrameStartIndex, (byte) 'a');
        // Complete response for 2nd Data frame
        responseBytes[secondDataFrameStartIndex] = 0x00; // type Data Frame
        responseBytes[secondDataFrameStartIndex + 1] = frameDataLengthBytes[0];
        responseBytes[secondDataFrameStartIndex + 2] = frameDataLengthBytes[1];
        Arrays.fill(responseBytes, secondDataFrameStartIndex + 3, secondDataFrameStartIndex + 3 + dataPerFrame, (byte) 'a');

        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost"))
                .build();

        // When
        HttpResponse<InputStream> httpResponse = http3Connection.send(request, HttpResponse.BodyHandlers.ofInputStream());

        // Then
        assertThat(httpResponse.statusCode()).isEqualTo(200);
        assertThat(httpResponse.body()).isNotNull();
        byte[] actual = httpResponse.body().readAllBytes();
        assertThat(actual).hasSize(nrOfDataFrames * dataPerFrame);
        assertThat(actual).containsOnly((byte) 'a');
    }

    @Test
    public void testResponseCanHaveTrailingHeadersFrame() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length (payload omitted for the test, is covered by the mock decoder
                // Complete response for Data frame
                0x00, // type Data Frame
                0x05, // payload length
                0x4e, // 'N'
                0x69, // 'i'
                0x63, // 'c'
                0x65, // 'e'
                0x21, // '!'
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length (payload omitted for the test, is covered by the mock decoder
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes, Map.of(":status", "200", "Content-Type", "crap"), Map.of("x-whatever", "true"), Map.of("header-number", "3"));

        HttpRequest request = dummyRequest();

        HttpResponse<String> httpResponse = http3Connection.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(httpResponse.statusCode()).isEqualTo(200);
        assertThat(httpResponse.body()).isEqualTo("Nice!");
        assertThat(httpResponse.headers().map()).containsKeys("Content-Type", "x-whatever");
    }

    @Test
    public void noDataFrameMeansEmptyResponseBody() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[]{
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = dummyRequest();

        HttpResponse<String> response = http3Connection.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.body()).isEmpty();
    }

    @Test
    public void reservedLargeFrameTypeIsIgnored() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Reserved frame type: 3344129617399856696 (0x2E68BC2B47FB3E38) = 3344129617399856675 * 31 + 33
                (byte) (0x2E | 0xc0),  // Variable length integer: 8 bytes => most significant 2 bits are 1
                0x68,
                (byte) 0xBC,
                0x2B,
                0x47,
                (byte) 0xFB,
                0x3E,
                0x38,
                0x03, // Length 0
                0x01,
                0x02,
                0x03,
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length (payload omitted for the test, is covered by the mock decoder
                // Complete response for Data frame
                0x00, // type Data Frame
                0x05, // payload length
                0x4e, // 'N'
                0x69, // 'i'
                0x63, // 'c'
                0x65, // 'e'
                0x21, // '!'
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = dummyRequest();

        HttpResponse<String> httpResponse = http3Connection.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(httpResponse.statusCode()).isEqualTo(200);
        assertThat(httpResponse.body()).isEqualTo("Nice!");
    }

    @Test
    void unknownFramesBeforeHeadersFrameUpToTheLimitShouldBeIgnored() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        for (int i = 0; i < MAX_UNKNOWN_FRAMES_BEFORE_HEADERS; i++) {
            response.write(new byte[] { 0x21, 0x00 });
        }
        response.write(ByteUtils.hexToBytes("01 00 00 05 4e69636521"));
        mockQuicConnectionWithStreams(http3Connection, response.toByteArray());

        // When
        HttpResponse<String> httpResponse = http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());

        // Then
        assertThat(httpResponse.statusCode()).isEqualTo(200);
        assertThat(httpResponse.body()).isEqualTo("Nice!");
    }

    @Test
    void unknownFramesInterleavedWithResponseFramesShouldBeIgnored() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        //                                          Headers Reserved Data          Reserved       Data       Reserved Headers (trailers)
        byte[] responseBytes = ByteUtils.hexToBytes("01 00   21 00    00 03 4e6963 4138 03 010203 00 02 6521 4157 00  01 00");
        mockQuicConnectionWithStreams(http3Connection, responseBytes, Map.of(":status", "200"), Map.of("x-trailer", "present"));

        // When
        HttpResponse<String> httpResponse = http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());

        // Then
        assertThat(httpResponse.statusCode()).isEqualTo(200);
        assertThat(httpResponse.body()).isEqualTo("Nice!");
        assertThat(httpResponse.headers().firstValue("x-trailer")).contains("present");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "01 00  00 05 4e69636521  21 00",                  // after last data frame
            "01 00  00 05 4e69636521  4138 03 010203",         // after last data frame, with payload
            "01 00  00 05 4e69636521  21 00  01 00",           // between last data frame and trailing headers frame
            "01 00  00 05 4e69636521  01 00  4157 00",         // after trailing headers frame
            "01 00  00 05 4e69636521  01 00  4157 00  21 00"   // multiple after trailing headers frame
    })
    void unknownFramesAfterResponseDataShouldBeIgnored(String frames) throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, ByteUtils.hexToBytes(frames));

        // When
        HttpResponse<String> httpResponse = http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());

        // Then
        assertThat(httpResponse.statusCode()).isEqualTo(200);
        assertThat(httpResponse.body()).isEqualTo("Nice!");
        verifyNotClosed(quicConnection);
    }

    @Test
    void unknownFramesInResponseWithoutDataFramesShouldBeIgnored() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        //                                                        Headers Reserved Reserved
        mockQuicConnectionWithStreams(http3Connection, ByteUtils.hexToBytes("01 00   21 00    4138 03 010203"));

        // When
        HttpResponse<String> httpResponse = http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());

        // Then
        assertThat(httpResponse.statusCode()).isEqualTo(200);
        assertThat(httpResponse.body()).isEmpty();
        verifyNotClosed(quicConnection);
    }
    //endregion

    //region response error handling
    @Test
    void tooManyUnknownFramesBeforeHeadersFrameShouldLeadToConnectionError() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        for (int i = 0; i < MAX_UNKNOWN_FRAMES_BEFORE_HEADERS + 1; i++) {
            response.write(new byte[] { 0x21, 0x00 });
        }
        response.write(ByteUtils.hexToBytes("01 00 00 05 4e69636521"));
        mockQuicConnectionWithStreams(http3Connection, response.toByteArray());

        // When
        assertThatThrownBy(() ->
                http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(ProtocolException.class);

        // Then
        verifyClosedWith(quicConnection, H3_EXCESSIVE_LOAD);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "00 03 616263",        // DATA
            "04 00",               // SETTINGS
            "02 00",               // frame types reserved because they were used in HTTP/2
            "06 00",
            "08 00",
            "09 00",
            "21 00 00 03 616263"   // reserved frame followed by DATA
    })
    void frameThatIsNotAllowedBeforeHeadersFrameShouldLeadToConnectionError(String frames) throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, ByteUtils.hexToBytes(frames + "01 00 00 05 4e69636521"));

        // When
        assertThatThrownBy(() ->
                http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(ProtocolException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_UNEXPECTED);
    }

    @ParameterizedTest
    @ValueSource(strings = { "02", "06", "08", "09" })
    void frameTypeReservedBecauseItWasUsedInHttp2InResponseBodyShouldLeadToConnectionError(String frameType) throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        //                                                        Headers Data          Frame used in HTTP/2  Data
        mockQuicConnectionWithStreams(http3Connection, ByteUtils.hexToBytes("01 00   00 03 4e6963  " + frameType + " 00  00 02 6521"));

        // When
        assertThatThrownBy(() ->
                http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_UNEXPECTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "01 00  02 00  00 03 4e6963",          // directly after headers frame, before first data frame
            "01 00  00 03 4e6963  06 00",          // after last data frame
            "01 00  08 00",                        // response without data frames
            "01 00  00 03 4e6963  01 00  09 00"    // after trailing headers frame
    })
    void frameTypeReservedBecauseItWasUsedInHttp2AnywhereInResponseBodyShouldLeadToConnectionError(String frames) throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, ByteUtils.hexToBytes(frames));

        // When
        assertThatThrownBy(() ->
                http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_UNEXPECTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "01 00  00 05 4e69636521  21 05 010203",         // payload of unknown frame truncated
            "01 00  00 05 4e69636521  21",                   // length of unknown frame missing
            "01 00  00 05 4e69636521  ee68bc",               // type of unknown frame truncated
            "01 00  21 05 010203",                           // response without data frames
            "01 00  00 05 4e69636521  01 00  21 05 0102"     // after trailing headers frame
    })
    void truncatedUnknownFrameAtEndOfResponseShouldLeadToConnectionError(String frames) throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, ByteUtils.hexToBytes(frames));

        // When
        assertThatThrownBy(() ->
                http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_ERROR);
    }

    @Test
    public void testMissingHeaderFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Complete response for Data frame
                0x00, // type Data Frame
                0x05, // payload length
                0x4e, // 'N'
                0x69, // 'i'
                0x63, // 'c'
                0x65, // 'e'
                0x21, // '!'
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(new URI("http://localhost"))
                .build();

        assertThatThrownBy(
                () -> http3Connection.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("onnection error");

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_UNEXPECTED);
    }

    @Test
    public void testStreamAbortedInHeadersFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[]{
                // Partial response for Headers frame, to model aborted stream
                0x01, // type Headers Frame
                0x0f, // payload length
        };

        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        // When
        assertThatThrownBy(() ->
                http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_ERROR);
    }

    @Test
    void receivingEmptyResponseShouldLeadToConnectionError() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        byte[] responseBytes = new byte[0];
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        // When
        assertThatThrownBy(() ->
                http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_ERROR);
    }

    @Test
    public void sendAsyncStreamAbortedInHeadersFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[]{
                // Partial response for Headers frame, to model aborted stream
                0x01, // type Headers Frame
                0x0f, // payload length
        };

        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        // When
        CompletableFuture<HttpResponse<String>> result = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), HttpResponse.BodyHandlers.ofString(), result);
        assertThatThrownBy(() ->
                result.get())
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IOException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_ERROR);
    }

    @Test
    public void testStreamAbortedInDataFrame() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
                // Partial response for Data frame, to model aborted stream
                0x00, // type Data Frame
                0x15, // payload length, obviously longer than actual payload
                0x4e, // 'N'
                0x69, // 'i'
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = dummyRequest();

        assertThatThrownBy(
                () -> http3Connection.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class)
                .isInstanceOf(EOFException.class);

        verifyClosedWith(quicConnection, H3_FRAME_ERROR);
    }

    @Test
    public void sendAsyncResponseStreamAbortedInDataFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
                // Partial response for Data frame, to model aborted stream
                0x00, // type Data Frame
                0x15, // payload length, obviously longer than actual payload
                0x4e, // 'N'
                0x69, // 'i'
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = dummyRequest();

        // When
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        http3Connection.sendAsync(request, HttpResponse.BodyHandlers.ofString(), response);

        // Then
        assertThatThrownBy(() -> response.get())
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(EOFException.class);
        assertThat(response.isCompletedExceptionally()).isTrue();
        verifyClosedWith(quicConnection, H3_FRAME_ERROR);
    }

    @Test
    public void otherIOExceptionWhileReadingResponseDoesNotSendConnectionError() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        InputStream brokenStream = mock(InputStream.class);
        when(brokenStream.read()).thenThrow(new SocketException("Simulated IO error"));
        when(brokenStream.read(any(byte[].class))).thenThrow(new SocketException("Simulated IO error"));
        when(brokenStream.read(any(byte[].class), anyInt(), anyInt())).thenThrow(new SocketException("Simulated IO error"));
        mockQuicConnectionWithStream(http3Connection, brokenStream);

        assertThatThrownBy(() ->
                // When
                http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                // Then
                .isInstanceOf(IOException.class);

        verifyNotClosed(quicConnection);
    }

    @Test
    void incompleteTrailingHeaderFrame() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
                // Minimal Data frame
                0x00, // type Data Frame
                0x01, // payload length
                0x23, // '#'
                // Trailing header frame, but incomplete
                0x01, // type Headers Frame
                0x0f, // payload length
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = dummyRequest();

        assertThatThrownBy(
                () -> http3Connection.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class)
                .isInstanceOf(EOFException.class);

        verifyClosedWith(quicConnection, H3_FRAME_ERROR);
    }
    @Test
    void dataFrameAfterTrailingHeaderFrame() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
                // Minimal Data frame
                0x00, // type Data Frame
                0x01, // payload length
                0x21, // '!'
                // Trailing header frame (ok)
                0x01, // type Headers Frame
                0x00, // payload length
                // Additional Data frame (not allowed after trailing headers)
                0x00, // type Data Frame
                0x01, // payload length
                0x3f, // '?'
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        HttpRequest request = dummyRequest();

        assertThatThrownBy(
                () -> http3Connection.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class)
                .isInstanceOf(EOFException.class);

        verifyClosedWith(quicConnection, H3_FRAME_UNEXPECTED);
    }

    @Test
    void missingStatusCodeInResponseShouldLeadToStreamError() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
                // Complete response for Data frame
                0x00, // type Data Frame
                0x01, // payload length
                0x23, // '#'
        };
        QuicStream quicStream = mockQuicConnectionWithStreams(http3Connection, responseBytes, Map.of("content-type", "whatever"));// No :status header

        HttpRequest request = dummyRequest();

        assertThatThrownBy(
                // When
                () -> http3Connection.send(request, HttpResponse.BodyHandlers.ofString()))
                // Then
                .isInstanceOf(IOException.class);

        verifyStreamError(quicStream, H3_MESSAGE_ERROR);
    }

    @Test
    void whenReceivedHeaderIsLargerThanMaxSendThrowsProtocolException() throws Exception {
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        FieldSetter.setField(http3Connection, Http3ClientConnectionImpl.class, "maxReceivedHeaderSize", 250);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x40, (byte) 0xff, // payload length (255 bytes, larger than max of 250)
                // Complete response for Data frame
                0x00, // type Data Frame
                0x01, // payload length
                0x23, // '#'
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        assertThatThrownBy(() -> http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    void whenReceivedHeaderIsLargerThanMaxSendAsyncCompletesWithProtocolException() throws Exception {
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        FieldSetter.setField(http3Connection, Http3ClientConnectionImpl.class, "maxReceivedHeaderSize", 250);

        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x40, (byte) 0xff, // payload length (255 bytes, larger than max of 250)
                // Complete response for Data frame
                0x00, // type Data Frame
                0x01, // payload length
                0x23, // '#'
        };
        mockQuicConnectionWithStreams(http3Connection, responseBytes);

        CompletableFuture<HttpResponse<String>> result = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), HttpResponse.BodyHandlers.ofString(), result);
        assertThatThrownBy(() -> result.get())
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ProtocolException.class);
    }

    @Test
    void whenReceivedHeaderIsLargerThanMaxHeaderSizePropertyProtocolExceptionIsThrown() throws Exception {
        Http3ClientConnectionImpl http3Connection = createConnectionWithMaxHeaderSizeProperty("250");
        mockQuicConnectionWithStreams(http3Connection, responseWithHeadersFrameOfSize(251));

        assertThatThrownBy(() -> http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(ProtocolException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "-1" })
    void whenMaxHeaderSizePropertyIsZeroOrNegativeThereIsNoLimit(String propertyValue) throws Exception {
        Http3ClientConnectionImpl http3Connection = createConnectionWithMaxHeaderSizeProperty(propertyValue);
        // Larger than default max header size
        mockQuicConnectionWithStreams(http3Connection, responseWithHeadersFrameOfSize(400 * 1024));

        HttpResponse<String> httpResponse = http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());
        assertThat(httpResponse.statusCode()).isEqualTo(200);
    }

    @Test
    void whenReceivedBodyIsLargerThanMaxBodySizePropertyIOExceptionIsThrown() throws Exception {
        Http3ClientConnectionImpl http3Connection = createConnectionWithMaxBodySizeProperty("100");
        mockQuicConnectionWithStreams(http3Connection, responseWithDataFrameOfSize(101));

        assertThatThrownBy(() -> http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);
    }

    @Test
    void whenReceivedBodyIsEqualToMaxBodySizePropertyResponseIsReceived() throws Exception {
        Http3ClientConnectionImpl http3Connection = createConnectionWithMaxBodySizeProperty("100");
        mockQuicConnectionWithStreams(http3Connection, responseWithDataFrameOfSize(100));

        HttpResponse<String> httpResponse = http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());
        assertThat(httpResponse.body()).hasSize(100);
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "-1" })
    void whenMaxBodySizePropertyIsZeroOrNegativeThereIsNoLimit(String propertyValue) throws Exception {
        Http3ClientConnectionImpl http3Connection = createConnectionWithMaxBodySizeProperty(propertyValue);
        mockQuicConnectionWithStreams(http3Connection, responseWithDataFrameOfSize(100_000));

        HttpResponse<String> httpResponse = http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());
        assertThat(httpResponse.body()).hasSize(100_000);
    }

    @Test
    void whenMaxBodySizePropertyIsInvalidThereIsNoLimit() throws Exception {
        Http3ClientConnectionImpl http3Connection = createConnectionWithMaxBodySizeProperty("not-a-number");
        mockQuicConnectionWithStreams(http3Connection, responseWithDataFrameOfSize(100_000));

        HttpResponse<String> httpResponse = http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());
        assertThat(httpResponse.body()).hasSize(100_000);
    }
    //endregion

    //region test private/protected methods
    @Test
    public void setupConnectOnlyOnce() throws Exception {
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        QuicClientConnection quicConnection = mockQuicConnection(http3Connection);
        when(quicConnection.isConnected()).thenReturn(false, true);  // Assuming (knowing) that Http3Connection.connect calls QuicConnection.isConnected once

        http3Connection.connect();
        http3Connection.connect();

        verify(quicConnection, times(1)).connect();
    }
    //endregion

    //region connect
    @Test
    void connectingWhenQuicConnectionIsClosedShouldThrowIllegalStateExceptionSayingCannotConnect() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        QuicClientConnection quicConnection = (QuicClientConnection) new FieldReader(http3Connection, Http3ConnectionImpl.class, "quicConnection").read();
        quicConnection.close();

        // When
        assertThatThrownBy(() -> http3Connection.connect())
                // Then
                // Http3Client relies on this (Kwik) exception and message to recognize a connection that cannot be used anymore
                .isInstanceOf(IllegalStateException.class)
                .satisfies(e -> assertThat(e.getMessage().toLowerCase()).contains("cannot connect"));
    }
    //endregion

    //region shutdown and termination
    @Test
    void sendAfterShutdownShouldThrowIOException() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);

        // When
        http3Connection.shutdown();

        // Then
        assertThatThrownBy(() -> http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class)
                .hasMessage("closed");
        verify(quicConnection, never()).createStream(anyBoolean());
    }

    @Test
    void sendAsyncAfterShutdownShouldCompleteExceptionallyWithoutSendingRequest() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);

        // When
        http3Connection.shutdown();
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), HttpResponse.BodyHandlers.ofString(), response);

        // Then
        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(IOException.class)
                .hasMessage("closed");
        verify(quicConnection, never()).createStream(anyBoolean());
    }

    @Test
    void sendConnectAfterShutdownShouldThrowIOException() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[] { 0x01, 0x00 });
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // When
        http3Connection.shutdown();

        // Then
        assertThatThrownBy(() -> http3Connection.sendConnect(connectRequest))
                .isInstanceOf(IOException.class)
                .hasMessage("closed");
        verify(quicConnection, never()).createStream(anyBoolean());
    }

    @Test
    void sendExtendedConnectAfterShutdownShouldThrowIOExceptionWithoutWaitingForSettingsFrame() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[] { 0x01, 0x00 });
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // When
        http3Connection.shutdown();

        // Then
        // No SETTINGS frame is received: when it would wait for it, it would throw ProtocolException after the timeout
        assertThatThrownBy(() -> http3Connection.sendExtendedConnectAndGetResponse(connectRequest, "websocket", "https", Duration.ofSeconds(5)))
                .isInstanceOf(IOException.class)
                .hasMessage("closed");
        verify(quicConnection, never()).createStream(anyBoolean());
    }

    @Test
    void sendExtendedConnectAfterShutdownShouldThrowIOExceptionWhenSettingsFrameIsReceived() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[] { 0x01, 0x00 });
        http3Connection.handleIncomingStream(createControlStream(SETTINGS_ENABLE_CONNECT_PROTOCOL, 1));
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // When
        http3Connection.shutdown();

        // Then
        assertThatThrownBy(() -> http3Connection.sendExtendedConnectAndGetResponse(connectRequest, "websocket", "https", Duration.ofMillis(100)))
                .isInstanceOf(IOException.class)
                .hasMessage("closed");
        verify(quicConnection, never()).createStream(anyBoolean());
    }

    @Test
    void connectAfterShutdownShouldThrowIOException() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        QuicClientConnection quicConnection = mockQuicConnection(http3Connection);

        // When
        http3Connection.shutdown();

        // Then
        assertThatThrownBy(() -> http3Connection.connect())
                .isInstanceOf(IOException.class)
                .hasMessage("closed");
        verify(quicConnection, never()).connect();
    }

    @Test
    void awaitTerminationShouldWaitForConnectInProgress() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        QuicClientConnection quicConnection = mockQuicConnection(http3Connection);
        CountDownLatch connecting = new CountDownLatch(1);
        CountDownLatch connectReleased = new CountDownLatch(1);
        blockQuicConnect(quicConnection, connecting, connectReleased);

        CompletableFuture<Void> connectResult = connectInBackground(http3Connection).result;
        assertThat(connecting.await(5, TimeUnit.SECONDS)).isTrue();

        // When
        http3Connection.shutdown();
        boolean ready = http3Connection.awaitTermination(Duration.ofMillis(50));
        // Then
        assertThat(ready).isFalse();

        // And when
        FutureTask<Boolean> termination = awaitTerminationInBackground(http3Connection, Duration.ofSeconds(5));
        connectReleased.countDown();

        // Then
        assertThat(termination.get(5, TimeUnit.SECONDS)).isTrue();
        connectResult.get(5, TimeUnit.SECONDS);  // Connect started before shutdown, so should complete normally
    }

    @Test
    void awaitTerminationWithoutShutdownShouldReturnFalse() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        // When
        boolean terminated = http3Connection.awaitTermination(Duration.ofMillis(10));

        // Then
        assertThat(terminated).isFalse();
    }

    @Test
    void awaitTerminationAfterShutdownWithoutRequestsShouldReturnTrue() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.awaitTermination(Duration.ofMillis(10))).isTrue();
    }

    @Test
    void awaitTerminationAfterCompletedSendShouldReturnTrue() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);
        http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.awaitTermination(Duration.ofMillis(10))).isTrue();
    }

    @Test
    void awaitTerminationAfterCompletedSendAsyncShouldReturnTrue() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), HttpResponse.BodyHandlers.ofString(), response);
        response.get(5, TimeUnit.SECONDS);

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.awaitTermination(Duration.ofMillis(10))).isTrue();
    }

    @Test
    void awaitTerminationAfterFailedSendShouldReturnTrue() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        byte[] abortedResponse = new byte[] {
                0x01, // type Headers Frame
                0x0f, // payload length, but payload is missing
        };
        mockQuicConnectionWithStreams(http3Connection, abortedResponse);
        assertThatThrownBy(() -> http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.awaitTermination(Duration.ofMillis(10))).isTrue();
    }

    @Test
    void awaitTerminationAfterFailedSendAsyncShouldReturnTrue() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        byte[] abortedResponse = new byte[] {
                0x01, // type Headers Frame
                0x0f, // payload length, but payload is missing
        };
        mockQuicConnectionWithStreams(http3Connection, abortedResponse);
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), HttpResponse.BodyHandlers.ofString(), response);
        assertThat(response).isCompletedExceptionally();

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.awaitTermination(Duration.ofMillis(10))).isTrue();
    }

    @Test
    void awaitTerminationAfterStreamCreationFailedShouldReturnTrue() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        QuicClientConnection quicConnection = mockQuicConnection(http3Connection);
        when(quicConnection.createStream(anyBoolean())).thenThrow(new IOException("no more streams"));
        assertThatThrownBy(() -> http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class)
                .hasMessage("no more streams");

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.awaitTermination(Duration.ofMillis(10))).isTrue();
    }

    @Test
    void awaitTerminationShouldTimeOutWhenSendIsStillInProgress() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        try {
            responseStream.awaitReadBlocked();

            // When
            http3Connection.shutdown();

            // Then
            assertThat(http3Connection.awaitTermination(Duration.ofMillis(50))).isFalse();
        }
        finally {
            responseStream.release();
            response.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void awaitTerminationShouldReturnTrueWhenInProgressSendCompletes() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();
        http3Connection.shutdown();

        // When
        boolean ready = http3Connection.awaitTermination(Duration.ofMillis(100));
        assertThat(ready).isFalse();

        // And When
        FutureTask<Boolean> termination = awaitTerminationInBackground(http3Connection, Duration.ofSeconds(5));
        responseStream.release();

        // Then
        assertThat(termination.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(response.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    }

    @Test
    void awaitTerminationShouldReturnTrueWhenInProgressSendAsyncCompletes() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        Thread sender = new Thread(() -> {
            try {
                http3Connection.sendAsync(dummyRequest(), HttpResponse.BodyHandlers.ofString(), response);
            }
            catch (URISyntaxException e) {
                response.completeExceptionally(e);
            }
        });
        sender.start();
        responseStream.awaitReadBlocked();

        // When
        http3Connection.shutdown();
        boolean ready = http3Connection.awaitTermination(Duration.ofMillis(50));
        // Then
        assertThat(ready).isFalse();

        // And When
        FutureTask<Boolean> termination = awaitTerminationInBackground(http3Connection, Duration.ofSeconds(5));
        responseStream.release();

        // Then
        assertThat(termination.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(response.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    }

    @Test
    void awaitTerminationShouldWaitUntilSendAsyncResponseBodyIsReceived() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
                // Complete response for Data frame
                0x00, // type Data Frame
                0x05, // payload length
                0x4e, 0x69, 0x63, 0x65, 0x21, // 'Nice!'
        };
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection, responseBytes, 7);
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), HttpResponse.BodyHandlers.ofString(), response);
        responseStream.awaitReadBlocked();  // Headers are received, body is being read

        // When
        http3Connection.shutdown();
        boolean ready = http3Connection.awaitTermination(Duration.ofMillis(50));
        // Then
        assertThat(ready).isFalse();

        // When
        FutureTask<Boolean> termination = awaitTerminationInBackground(http3Connection, Duration.ofSeconds(5));
        responseStream.release();

        // Then
        assertThat(termination.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(response.get(5, TimeUnit.SECONDS).body()).isEqualTo("Nice!");
    }

    @Test
    void awaitTerminationShouldNotReturnTrueBeforeSendAsyncResponseIsDelivered() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);
        // Body subscriber whose body is complete right away, so the body completion callback runs in the calling thread
        HttpResponse.BodyHandler<String> alreadyCompletedBody = responseInfo -> new HttpResponse.BodySubscriber<>() {
            @Override
            public CompletionStage<String> getBody() {
                return CompletableFuture.completedFuture("body");
            }
            @Override
            public void onSubscribe(Flow.Subscription subscription) {}
            @Override
            public void onNext(List<ByteBuffer> item) {}
            @Override
            public void onError(Throwable throwable) {}
            @Override
            public void onComplete() {}
        };
        AtomicReference<Boolean> terminatedWhileDelivering = new AtomicReference<>();
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        response.thenRun(() -> {
            // This runs as (last) part of the completion of the response future.
            http3Connection.shutdown();
            try {
                terminatedWhileDelivering.set(http3Connection.awaitTermination(Duration.ZERO));
            }
            catch (InterruptedException e) {}
        });

        // When
        http3Connection.sendAsync(dummyRequest(), alreadyCompletedBody, response);

        // Then
        assertThat(terminatedWhileDelivering.get()).isFalse();
        assertThat(http3Connection.awaitTermination(Duration.ZERO)).isTrue();
    }

    @Test
    void awaitTerminationShouldNotWaitLongerThanDurationWhenWokenUpBeforeRequestsHaveCompleted() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        try {
            responseStream.awaitReadBlocked();
            http3Connection.shutdown();
            long start = System.nanoTime();
            FutureTask<Boolean> termination = awaitTerminationInBackground(http3Connection, Duration.ofMillis(500));

            // When
            Thread.sleep(400);
            wakeUpAwaitTermination(http3Connection);  // Like a spurious wakeup: request still in progress

            // Then
            assertThat(termination.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(800));
        }
        finally {
            responseStream.release();
            response.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void shutdownWithoutRequestsInProgressShouldCloseQuicConnection() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        QuicClientConnection quicConnection = mockQuicConnection(http3Connection);

        // When
        http3Connection.shutdown();

        // Then
        verify(quicConnection).close(eq((long) H3_NO_ERROR), any());
    }

    @Test
    void quicConnectionShouldBeClosedOnlyOnceWhenNoRequestsWereInProgress() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        QuicClientConnection quicConnection = mockQuicConnection(http3Connection);

        // When
        http3Connection.shutdown();
        http3Connection.awaitTermination(Duration.ZERO);
        http3Connection.shutdown();
        http3Connection.awaitTermination(Duration.ZERO);

        // Then
        verify(quicConnection, times(1)).close(anyLong(), any());
    }

    @Test
    void quicConnectionShouldBeClosedOnlyOnceWhenRequestWasInProgress() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();
        http3Connection.shutdown();
        FutureTask<Boolean> termination = awaitTerminationInBackground(http3Connection, Duration.ofSeconds(5));

        // When
        responseStream.release();
        assertThat(termination.get(5, TimeUnit.SECONDS)).isTrue();
        response.get(5, TimeUnit.SECONDS);
        http3Connection.shutdown();
        http3Connection.awaitTermination(Duration.ZERO);

        // Then
        verify(quicConnection, timeout(5000).times(1)).close(anyLong(), any());
        verify(quicConnection, after(100).times(1)).close(anyLong(), any());
    }

    @Test
    void shutdownShouldNotCloseQuicConnectionThatIsNotOwned() throws Exception {
        // Given
        QuicClientConnection quicConnection = mock(QuicClientConnection.class);
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl(quicConnection, false, Executors.newSingleThreadExecutor());

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.awaitTermination(Duration.ZERO)).isTrue();
        verify(quicConnection, never()).close(anyLong(), any());
    }

    @Test
    void quicConnectionShouldBeClosedWhenLastSendCompletesAfterShutdown() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();
        http3Connection.shutdown();
        verify(quicConnection, never()).close(anyLong(), any());

        // When
        responseStream.release();

        // Then
        assertThat(response.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        verify(quicConnection, timeout(5000).times(1)).close(eq((long) H3_NO_ERROR), any());
    }

    @Test
    void quicConnectionShouldBeClosedWhenLastSendAsyncResponseBodyIsReceivedAfterShutdown() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        byte[] responseBytes = new byte[] {
                // Partial response for Headers frame, the rest is covered by the mock decoder
                0x01, // type Headers Frame
                0x00, // payload length
                // Complete response for Data frame
                0x00, // type Data Frame
                0x05, // payload length
                0x4e, 0x69, 0x63, 0x65, 0x21, // 'Nice!'
        };
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection, responseBytes, 2);
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), HttpResponse.BodyHandlers.ofString(), response);
        responseStream.awaitReadBlocked();  // Headers are received, body is being read
        http3Connection.shutdown();
        verify(quicConnection, never()).close(anyLong(), any());

        // When
        responseStream.release();

        // Then
        assertThat(response.get(5, TimeUnit.SECONDS).body()).isEqualTo("Nice!");
        verify(quicConnection, timeout(5000).times(1)).close(eq((long) H3_NO_ERROR), any());
    }

    @Test
    void awaitTerminationShouldReturnFalseWhenRequestsCompleteButShutdownWasNotCalled() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();
        FutureTask<Boolean> termination = awaitTerminationInBackground(http3Connection, Duration.ofSeconds(5));

        // When
        responseStream.release();

        // Then
        assertThat(termination.get(5, TimeUnit.SECONDS)).isFalse();
        assertThat(response.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    }

    @Test
    void awaitTerminationShouldReturnTrueWhenShutdownIsCalledWhileWaiting() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();
        FutureTask<Boolean> termination = awaitTerminationInBackground(http3Connection, Duration.ofSeconds(5));

        // When
        http3Connection.shutdown();
        responseStream.release();

        // Then
        assertThat(termination.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(response.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    }

    @Test
    void isTerminatedWithoutShutdownShouldReturnFalse() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        // Then
        assertThat(http3Connection.isTerminated()).isFalse();
    }

    @Test
    void isTerminatedAfterShutdownWithoutRequestsShouldReturnTrue() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.isTerminated()).isTrue();
    }

    @Test
    void isTerminatedShouldReturnFalseUntilInProgressSendCompletes() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();

        // When
        http3Connection.shutdown();

        // Then
        assertThat(http3Connection.isTerminated()).isFalse();

        // And When
        responseStream.release();
        response.get(5, TimeUnit.SECONDS);

        // Then
        assertThat(http3Connection.awaitTermination(Duration.ofSeconds(5))).isTrue();
        assertThat(http3Connection.isTerminated()).isTrue();
    }
    //endregion

    //region CONNECT method
    @Test
    public void sendConnectShouldSendConnect() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[] { 0x01, 0x00});
        Encoder mockedQPackEncoder = mock(Encoder.class);
        when(mockedQPackEncoder.compressHeaders(anyList())).thenReturn(ByteBuffer.allocate(0));
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("qpackEncoder"), mockedQPackEncoder);

        // When
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();
        http3Connection.sendConnect(connectRequest);

        // Then
        ArgumentCaptor<List<Map.Entry<String, String>>> headersCaptor = ArgumentCaptor.forClass(List.class);
        verify(mockedQPackEncoder).compressHeaders(headersCaptor.capture());
        Map<String, String> headers = headersCaptor.getValue().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertThat(headers).containsAllEntriesOf(Map.of(":method", "CONNECT", ":authority", "proxy.net:443"));
    }

    @Test
    public void sendConnectShouldHandleEmptyResponse() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[0]);

        // When
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // Then
        assertThatThrownBy(() -> http3Connection.sendConnect(connectRequest))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void sendConnectShouldThrowWhenStatusNot2xx() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[] { 0x01, 0x00 }, Map.of(":status", "404"));

        // When
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // Then
        assertThatThrownBy(() -> http3Connection.sendConnect(connectRequest))
                .isInstanceOf(HttpError.class)
                .hasMessageContaining("404");
    }

    @Test
    public void httpStreamShouldCopyAllBytesIntoDataFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        ByteArrayOutputStream requestOutputStream = new ByteArrayOutputStream();
        mockQuicConnectionWithStreams(http3Connection, requestOutputStream, new byte[]{ 0x01, 0x00 });

        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();
        HttpStream httpStream = http3Connection.sendConnect(connectRequest);
        requestOutputStream.reset();  // Clear any data written during CONNECT request

        // When
        httpStream.getOutputStream().write("hello world".getBytes(StandardCharsets.UTF_8));

        // Then
        byte[] sentData = requestOutputStream.toByteArray();
        assertThat(sentData[0]).isEqualTo((byte) 0x00); // DataFrame Type
        assertThat(sentData[1]).isEqualTo((byte) 11);   // Length
        assertThat(new String(Arrays.copyOfRange(sentData, 2, 13))).isEqualTo("hello world");
    }

    @Test
    public void httpStreamShouldCopyAllWrittenBytesIntoDataFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        ByteArrayOutputStream requestOutputStream = new ByteArrayOutputStream();
        mockQuicConnectionWithStreams(http3Connection, requestOutputStream, new byte[]{ 0x01, 0x00 });

        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();
        HttpStream httpStream = http3Connection.sendConnect(connectRequest);
        requestOutputStream.reset();  // Clear any data written during CONNECT request

        // When
        byte[] dataBytes = "hello world".getBytes(StandardCharsets.UTF_8);
        httpStream.getOutputStream().write(dataBytes, 3, 5);

        // Then
        byte[] sentData = requestOutputStream.toByteArray();
        assertThat(sentData[0]).isEqualTo((byte) 0x00); // DataFrame Type
        assertThat(sentData[1]).isEqualTo((byte) 5);   // Length
        assertThat(new String(Arrays.copyOfRange(sentData, 2, 2 + 5))).isEqualTo("lo wo");
    }

    @Test
    public void httpStreamShouldCopySingleByteDataFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        ByteArrayOutputStream requestOutputStream = new ByteArrayOutputStream();
        mockQuicConnectionWithStreams(http3Connection, requestOutputStream, new byte[]{ 0x01, 0x00 });

        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();
        HttpStream httpStream = http3Connection.sendConnect(connectRequest);
        requestOutputStream.reset();  // Clear any data written during CONNECT request

        // When
        httpStream.getOutputStream().write(66);

        // Then
        byte[] sentData = requestOutputStream.toByteArray();
        assertThat(sentData.length).isEqualTo(3);
        assertThat(sentData[0]).isEqualTo((byte) 0x00); // DataFrame Type
        assertThat(sentData[1]).isEqualTo((byte) 1);   // Length
        assertThat(sentData[2]).isEqualTo((byte) 66);  // 'B'
    }

    @Test
    public void httpStreamShouldCopyBytesFromDataFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        //                                       Header Frame  Data Frame       Data Frame  Data Frame
        byte[] inputData = ByteUtils.hexToBytes("01 00         00 05 68656c6c6f 00 01 20    00 05 776f726c64");
        mockQuicConnectionWithStreams(http3Connection, inputData);

        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();
        HttpStream httpStream = http3Connection.sendConnect(connectRequest);

        // When
        byte[] buffer = new byte[100];
        ByteBuffer data = ByteBuffer.allocate(100);
        int c;
        while ((c = httpStream.getInputStream().read(buffer)) > 0) {
            data.put(buffer, 0, c);
        }

        assertThat(data.position()).isEqualTo(11);
        assertThat(new String(Arrays.copyOfRange(data.array(), 0, 11))).isEqualTo("hello world");
    }

    @Test
    public void httpStreamShouldCopyByteArrayRangeFromDataFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        //                                       Header Frame  Data Frame       Data Frame  Data Frame
        byte[] inputData = ByteUtils.hexToBytes("01 00         00 05 68656c6c6f 00 01 20    00 05 776f726c64");
        mockQuicConnectionWithStreams(http3Connection, inputData);

        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();
        HttpStream httpStream = http3Connection.sendConnect(connectRequest);

        // When
        byte[] data = new byte[100];
        int read = 0;
        int total = 0;
        while ((read = httpStream.getInputStream().read(data, total, data.length)) > 0) {
            total += read;
        }

        assertThat(total).isEqualTo(11);
        assertThat(new String(Arrays.copyOfRange(data, 0, 11))).isEqualTo("hello world");
    }

    @Test
    public void httpStreamShouldReadSingleBytesFromDataFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        //                                       Header Frame  Data Frame       Data Frame  Data Frame
        byte[] inputData = ByteUtils.hexToBytes("01 00         00 05 68656c6c6f 00 01 20    00 05 776f726c64");
        mockQuicConnectionWithStreams(http3Connection, inputData);

        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();
        HttpStream httpStream = http3Connection.sendConnect(connectRequest);

        // When
        ByteBuffer data = ByteBuffer.allocate(100);
        int b;
        while ((b = httpStream.getInputStream().read()) != -1) {
            data.put((byte) b);
        }

        assertThat(data.position()).isEqualTo(11);
        assertThat(new String(Arrays.copyOfRange(data.array(), 0, 11))).isEqualTo("hello world");
    }
    //endregion

    //region extended CONNECT method
    @Test
    public void sendExtendedConnectShouldFailWhenServerDoesNotSendSettingsFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // Then
        assertThatThrownBy(() ->
                // When
                http3Connection.sendExtendedConnect(connectRequest, "websocket", "https", Duration.ofMillis(10))
        ).isInstanceOf(ProtocolException.class);
    }

    @Test
    public void sendExtendedConnectShouldFailWhenServerDoesNotSupportIt() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        // Do _not_ send SETTINGS_ENABLE_CONNECT_PROTOCOL setting on control stream
        http3Connection.handleIncomingStream(createControlStream());
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // Then
        assertThatThrownBy(() ->
                // When
                http3Connection.sendExtendedConnect(connectRequest, "websocket", "https", Duration.ofMillis(100))
        ).isInstanceOf(ProtocolException.class);
    }

    @Test
    public void sendExtendedConnectShouldSendProtocolPseudoHeader() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[] { 0x01, 0x00 });
        Encoder mockedQPackEncoder = mock(Encoder.class);
        when(mockedQPackEncoder.compressHeaders(anyList())).thenReturn(ByteBuffer.allocate(0));
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("qpackEncoder"), mockedQPackEncoder);

        http3Connection.handleIncomingStream(createControlStream(SETTINGS_ENABLE_CONNECT_PROTOCOL, 1));

        // When
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();
        http3Connection.sendExtendedConnect(connectRequest, "websocket", "https", Duration.ofMillis(100));

        // Then
        ArgumentCaptor<List<Map.Entry<String, String>>> headersCaptor = ArgumentCaptor.forClass(List.class);
        verify(mockedQPackEncoder).compressHeaders(headersCaptor.capture());
        Map<String, String> headers = headersCaptor.getValue().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertThat(headers).containsAllEntriesOf(Map.of(
                ":method", "CONNECT",
                ":authority", "proxy.net:443",
                ":protocol", "websocket",
                ":scheme", "https"
        ));
    }

    @Test
    public void sendExtendedConnectShouldSendPathPseudoHeader() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[] { 0x01, 0x00});
        Encoder mockedQPackEncoder = mock(Encoder.class);
        when(mockedQPackEncoder.compressHeaders(anyList())).thenReturn(ByteBuffer.allocate(0));
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("qpackEncoder"), mockedQPackEncoder);

        http3Connection.handleIncomingStream(createControlStream(SETTINGS_ENABLE_CONNECT_PROTOCOL, 1));

        // When
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443/ws/echo?apiKey=de67fa"))
                .build();
        http3Connection.sendExtendedConnect(connectRequest, "websocket", "https", Duration.ofMillis(100));

        // Then
        ArgumentCaptor<List<Map.Entry<String, String>>> headersCaptor = ArgumentCaptor.forClass(List.class);
        verify(mockedQPackEncoder).compressHeaders(headersCaptor.capture());
        Map<String, String> headers = headersCaptor.getValue().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertThat(headers).containsKeys(":path");
        String pathValue = headers.get(":path");
        assertThat(pathValue).isEqualTo("/ws/echo?apiKey=de67fa");
    }

    @Test
    public void sendExtendedConnectShouldSendHeaders() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, new byte[] { 0x01, 0x00});
        // Must use mocked encoder to be able to capture headers in validate step.
        Encoder mockedQPackEncoder = mock(Encoder.class);
        when(mockedQPackEncoder.compressHeaders(anyList())).thenReturn(ByteBuffer.allocate(0));
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("qpackEncoder"), mockedQPackEncoder);

        // Server must send SETTINGS_ENABLE_CONNECT_PROTOCOL setting on control stream in order to let client use extended CONNECT.
        http3Connection.handleIncomingStream(createControlStream(SETTINGS_ENABLE_CONNECT_PROTOCOL, 1));

        // When
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443/ws/echo?apiKey=de67fa"))
                .header("x-test", "testValue")
                .build();
        http3Connection.sendExtendedConnect(connectRequest, "websocket", "https", Duration.ofMillis(100));

        // Then
        ArgumentCaptor<List<Map.Entry<String, String>>> headersCaptor = ArgumentCaptor.forClass(List.class);
        verify(mockedQPackEncoder).compressHeaders(headersCaptor.capture());
        Map<String, String> headersSent = headersCaptor.getValue().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertThat(headersSent).containsKeys("x-test");
        assertThat(headersSent.get("x-test")).isEqualTo("testValue");
    }

    @Test
    public void sendExtendedConnectAndGetResponseShouldReturnNegotiatedProtocol() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionBuilder()
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(new ByteArrayInputStream(MOCK_HEADER))
                .withResponseHeaders(List.of(
                        Map.entry(":status", "200"),
                        Map.entry("wt-protocol", "\"my-protocol\"")))
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("https://example.com/wt"))
                .build();

        // When
        HttpResponse<HttpStream> result = http3Connection.sendExtendedConnectAndGetResponse(connectRequest, "webtransport", "https", Duration.ofMillis(100));

        // Then
        assertThat(result.headers().firstValue("wt-protocol")).contains("\"my-protocol\"");
    }

    @Test
    public void sendExtendedConnectAndGetResponseShouldReturnStreamWhenNoProtocolNegotiated() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionBuilder()
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(new ByteArrayInputStream(MOCK_HEADER))
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("https://example.com/wt"))
                .build();

        // When
        HttpResponse<HttpStream> result = http3Connection.sendExtendedConnectAndGetResponse(connectRequest, "webtransport", "https", Duration.ofMillis(100));

        // Then
        assertThat(result.body()).isNotNull();
        assertThat(result.headers().firstValue("wt-protocol")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "21 00",                       // reserved frame type 0x21 (N = 0) with empty payload
            "4138 03 010203",              // reserved frame type 312 (N = 9) with non-empty payload
            "4157 00 4176 05 0102030405",  // reserved frame types 343 and 374
            "ee68bc2b47fb3e38 02 0102"     // reserved frame type encoded as 8-byte variable length integer
    })
    public void sendExtendedConnectShouldIgnoreReservedFramesBeforeHeadersFrame(String reservedFrames) throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionBuilder()
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(new ByteArrayInputStream(ByteUtils.hexToBytes(reservedFrames + "01 00 00 03 616263")))
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("https://example.com/wt"))
                .build();

        // When
        HttpResponse<HttpStream> result = http3Connection.sendExtendedConnectAndGetResponse(connectRequest, "webtransport", "https", Duration.ofMillis(100));

        // Then
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.body().getInputStream().readAllBytes()).isEqualTo("abc".getBytes(StandardCharsets.US_ASCII));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "00 03 616263",        // DATA
            "04 00",               // SETTINGS
            "05 01 00",            // PUSH_PROMISE
            "07 01 00",            // GOAWAY
            "21 00 00 03 616263"   // reserved frame followed by DATA
    })
    public void sendExtendedConnectShouldFailWhenFrameThatIsNotAllowedPrecedesHeadersFrame(String frames) throws Exception {
        // Given
        Http3ClientConnectionBuilder connectionBuilder = new Http3ClientConnectionBuilder();
        Http3ClientConnection http3Connection = connectionBuilder
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(new ByteArrayInputStream(ByteUtils.hexToBytes(frames + "01 00")))
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("https://example.com/wt"))
                .build();

        // When
        assertThatThrownBy(() ->
                http3Connection.sendExtendedConnectAndGetResponse(connectRequest, "webtransport", "https", Duration.ofMillis(100))
        ).isInstanceOf(ProtocolException.class)
                .hasMessageContaining("Expected headers frame");

        // Then
        verifyClosedWith((QuicClientConnection) connectionBuilder.quicConnection(), H3_FRAME_UNEXPECTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "02 00",               // frame types reserved because they were used in HTTP/2
            "06 00",
            "08 00",
            "09 00",
            "21 00 02 00"          // reserved frame followed by frame used in HTTP/2
    })
    public void sendExtendedConnectShouldFailWhenFrameTypeReservedBecauseItWasUsedInHttp2PrecedesHeadersFrame(String frames) throws Exception {
        // Given
        Http3ClientConnectionBuilder connectionBuilder = new Http3ClientConnectionBuilder();
        Http3ClientConnection http3Connection = connectionBuilder
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(new ByteArrayInputStream(ByteUtils.hexToBytes(frames + "01 00")))
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("https://example.com/wt"))
                .build();

        // When
        assertThatThrownBy(() ->
                http3Connection.sendExtendedConnectAndGetResponse(connectRequest, "webtransport", "https", Duration.ofMillis(100))
        ).isInstanceOf(ProtocolException.class);

        // Then
        verifyClosedWith((QuicClientConnection) connectionBuilder.quicConnection(), H3_FRAME_UNEXPECTED);
    }

    @Test
    public void sendConnectShouldLeadToConnectionErrorWhenDataFramePrecedesHeadersFrame() throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, ByteUtils.hexToBytes("00 03 616263 01 00"));
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // When
        assertThatThrownBy(() -> http3Connection.sendConnect(connectRequest))
                .isInstanceOf(ProtocolException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_UNEXPECTED);
    }

    @ParameterizedTest
    @ValueSource(strings = { "02", "06", "08", "09" })
    public void sendConnectShouldLeadToConnectionErrorWhenFrameTypeReservedBecauseItWasUsedInHttp2PrecedesHeadersFrame(String frameType) throws Exception {
        // Given
        Http3ClientConnection http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        //                                                                  Frame used in HTTP/2  Headers
        mockQuicConnectionWithStreams(http3Connection, ByteUtils.hexToBytes(frameType + " 00            01 00"));
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://proxy.net:443"))
                .build();

        // When
        assertThatThrownBy(() -> http3Connection.sendConnect(connectRequest))
                .isInstanceOf(ProtocolException.class);

        // Then
        verifyClosedWith(quicConnection, H3_FRAME_UNEXPECTED);
    }

    @Test
    public void sendExtendedConnectShouldLeadToConnectionErrorWhenTooManyUnknownFramesPrecedeHeadersFrame() throws Exception {
        // Given
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        for (int i = 0; i < MAX_UNKNOWN_FRAMES_BEFORE_HEADERS + 1; i++) {
            response.write(new byte[] { 0x21, 0x00 });
        }
        response.write(MOCK_HEADER);
        Http3ClientConnectionBuilder connectionBuilder = new Http3ClientConnectionBuilder();
        Http3ClientConnection http3Connection = connectionBuilder
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(new ByteArrayInputStream(response.toByteArray()))
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("https://example.com/wt"))
                .build();

        // When
        assertThatThrownBy(() ->
                http3Connection.sendExtendedConnectAndGetResponse(connectRequest, "webtransport", "https", Duration.ofMillis(100))
        ).isInstanceOf(ProtocolException.class);

        // Then
        verifyClosedWith((QuicClientConnection) connectionBuilder.quicConnection(), H3_EXCESSIVE_LOAD);
    }
    //endregion

    //region stream handlers
    @Test
    public void registeredBidirectionalStreamHandlerShouldBeCalled() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        AtomicReference<HttpStream> httpStreamRef = new AtomicReference<>();
        Consumer<HttpStream> handler = (stream) -> {
            httpStreamRef.set(stream);
        };
        http3Connection.registerBidirectionalStreamHandler(handler);

        // When
        QuicStream bidirectionalQuicStream = mockBidirectionalQuicStream(1, null);
        http3Connection.handleIncomingStream(bidirectionalQuicStream);

        // Then
        assertThat(httpStreamRef.get()).isNotNull();
    }

    @Test
    public void serverInitiatedBidirectionalStreamShouldLeadToError() throws Exception {
        // Given
        Http3ClientConnectionBuilder connectionBuilder = new Http3ClientConnectionBuilder();
        Http3ClientConnectionImpl http3Connection = connectionBuilder
                .withDefaultQuicConnection()
                .build();

        // When
        QuicStream bidirectionalQuicStream = mockBidirectionalQuicStream(1, null);
        http3Connection.handleIncomingStream(bidirectionalQuicStream);

        // Then
        ArgumentCaptor<Long> errorCaptor = ArgumentCaptor.forClass(Long.class);
        verify(connectionBuilder.quicConnection()).close(errorCaptor.capture(), any());
        assertThat(errorCaptor.getValue()).isEqualTo(H3_STREAM_CREATION_ERROR);
    }

    @Test
    public void bidirectionalStreamHandlerShouldGetRawBytes() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);

        AtomicReference<HttpStream> httpStreamRef = new AtomicReference<>();
        Consumer<HttpStream> handler = (stream) -> {
            httpStreamRef.set(stream);
        };
        http3Connection.registerBidirectionalStreamHandler(handler);

        byte[] data = "test".getBytes(StandardCharsets.UTF_8);
        QuicStream bidirectionalQuicStream = mockBidirectionalQuicStream(1, data);

        // When
        http3Connection.handleIncomingStream(bidirectionalQuicStream);
        byte[] dataReadFromHttpStream = httpStreamRef.get().getInputStream().readNBytes(4);

        // Then
        assertThat(dataReadFromHttpStream).isEqualTo(data);
    }
    //endregion

    //region data on extended CONNECT stream
    @Test
    public void testSendDataOnConnectStream() throws Exception {
        // Given
        ByteArrayOutputStream quicOutputStream = new ByteArrayOutputStream();
        Http3ClientConnection http3Connection = new Http3ClientConnectionBuilder()
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(new ByteArrayInputStream(MOCK_HEADER), quicOutputStream)
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://example.com"))
                .build();
        HttpStream connectStream = http3Connection.sendExtendedConnect(connectRequest, "websocket", "https", Duration.ofMillis(100));

        // When
        int position = quicOutputStream.size();
        connectStream.getOutputStream().write(new byte[] { 0x01, 0x02, 0x03 });

        // Then
        byte[] data = Arrays.copyOfRange(quicOutputStream.toByteArray(), position, quicOutputStream.size());
        // 0x00: DataFrame type, 0x03: frame length.
        assertThat(data).isEqualTo(new byte[] { 0x00, 0x03, 0x01, 0x02, 0x03 });
    }

    @Test
    public void testReceiveDataOnConnectStream() throws Exception {
        // Given
        ByteArrayInputStream quicInputStream = new ByteArrayInputStream(new byte[] {
                FRAME_TYPE_HEADERS, 0x00,
                FRAME_TYPE_DATA, 0x04,
                0x00, 0x01, 0x02, 0x03
        });
        Http3ClientConnection http3Connection = new Http3ClientConnectionBuilder()
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(quicInputStream)
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("http://example.com"))
                .build();
        HttpStream connectStream = http3Connection.sendExtendedConnect(connectRequest, "websocket", "https", Duration.ofMillis(100));

        // When
        byte[] received = connectStream.getInputStream().readAllBytes();

        // Then
        assertThat(received).isEqualTo(new byte[] { 0x00, 0x01, 0x02, 0x03 });
    }

    @Test
    public void framesOfUnknownTypeOnConnectStreamShouldBeIgnored() throws Exception {
        // Given
        Http3ClientConnectionBuilder connectionBuilder = new Http3ClientConnectionBuilder();
        //                                                                          Headers Data         Reserved Reserved       Data
        ByteArrayInputStream quicInputStream = new ByteArrayInputStream(ByteUtils.hexToBytes("01 00   00 03 616263 21 00    4138 03 010203 00 03 646566"));
        Http3ClientConnection http3Connection = connectionBuilder
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(quicInputStream)
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("https://example.com/wt"))
                .build();
        HttpStream connectStream = http3Connection.sendExtendedConnect(connectRequest, "webtransport", "https", Duration.ofMillis(100));

        // When
        byte[] received = connectStream.getInputStream().readAllBytes();

        // Then
        assertThat(received).isEqualTo("abcdef".getBytes(StandardCharsets.US_ASCII));
        verifyNotClosed((QuicClientConnection) connectionBuilder.quicConnection());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "01 00",   // HEADERS
            "04 00",   // SETTINGS
            "02 00"    // frame type reserved because it was used in HTTP/2
    })
    public void frameOfKnownTypeOtherThanDataOnConnectStreamShouldLeadToConnectionError(String frame) throws Exception {
        // Given
        Http3ClientConnectionBuilder connectionBuilder = new Http3ClientConnectionBuilder();
        ByteArrayInputStream quicInputStream = new ByteArrayInputStream(ByteUtils.hexToBytes("01 00 00 03 616263" + frame + "00 03 646566"));
        Http3ClientConnection http3Connection = connectionBuilder
                .withEnableConnectProtocolSettings()
                .withBidirectionalQuicStream(quicInputStream)
                .build();
        HttpRequest connectRequest = HttpRequest.newBuilder()
                .uri(new URI("https://example.com/wt"))
                .build();
        HttpStream connectStream = http3Connection.sendExtendedConnect(connectRequest, "webtransport", "https", Duration.ofMillis(100));

        // When
        assertThatThrownBy(() -> connectStream.getInputStream().readAllBytes())
                .isInstanceOf(ProtocolException.class);

        // Then
        verifyClosedWith((QuicClientConnection) connectionBuilder.quicConnection(), H3_FRAME_UNEXPECTED);
    }
    //endregion

    //region shutdownNow
    @Test
    void shutdownNowShouldAbortSendWaitingForResponse() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();

        // When
        http3Connection.shutdownNow();

        // Then
        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IOException.class)
                .cause().hasMessage("shutdownNow");
        assertThat(http3Connection.awaitTermination(Duration.ofSeconds(5))).isTrue();
        verify(blockingStreamMock).abortReading(H3_REQUEST_CANCELLED);
        verify(blockingStreamMock).resetStream(H3_REQUEST_CANCELLED);
    }

    @Test
    void shutdownNowShouldAbortSendAsyncWaitingForResponse() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        HttpRequest request = dummyRequest();
        new Thread(() -> http3Connection.sendAsync(request, HttpResponse.BodyHandlers.ofString(), response)).start();
        responseStream.awaitReadBlocked();

        // When
        http3Connection.shutdownNow();

        // Then
        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IOException.class)
                .cause().hasMessage("shutdownNow");
        assertThat(http3Connection.awaitTermination(Duration.ofSeconds(5))).isTrue();
    }

    @Test
    void shutdownNowShouldAbortBodyBeingRead() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        byte[] responseBytes = new byte[] {
                0x01, 0x00,                         // Headers frame
                0x00, 0x05, 'h', 'e', 'l', 'l', 'o' // Data frame
        };
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection, responseBytes, responseBytes.length - 1);
        TerminalSignalCountingSubscriber subscriber = new TerminalSignalCountingSubscriber(true);
        CompletableFuture<HttpResponse<Void>> response = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), responseInfo -> subscriber, response);
        responseStream.awaitReadBlocked();

        // When
        http3Connection.shutdownNow();

        // Then
        verify(blockingStreamMock).abortReading(H3_REQUEST_CANCELLED);
        assertThatThrownBy(() -> subscriber.getBody().toCompletableFuture().get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IOException.class)
                .cause().hasMessage("shutdownNow");
    }

    @Test
    void shutdownNowShouldAbortBodyOfSubscriberThatIsNotRequestingData() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);
        TerminalSignalCountingSubscriber subscriber = new TerminalSignalCountingSubscriber(false);
        CompletableFuture<HttpResponse<Void>> response = new CompletableFuture<>();
        http3Connection.sendAsync(dummyRequest(), responseInfo -> subscriber, response);

        // When
        http3Connection.shutdownNow();

        // Then
        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IOException.class)
                .cause().hasMessage("shutdownNow");
        assertThatThrownBy(() -> subscriber.getBody().toCompletableFuture().get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IOException.class)
                .cause().hasMessage("shutdownNow");
        assertThat(subscriber.onErrorCount.get()).isEqualTo(1);
    }

    @Test
    void requestThatIsStartedWhileShutdownNowIsCalledShouldBeAborted() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithBlockingResponse(http3Connection);
        // shutdownNow is called after the request has been registered, but before its stream is tracked
        when(quicConnection.createStream(anyBoolean())).thenAnswer(invocation -> {
            http3Connection.shutdownNow();
            return blockingStreamMock;
        });

        // When
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);

        // Then
        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IOException.class)
                .cause().hasMessage("shutdownNow");
        verify(blockingStreamMock).resetStream(H3_REQUEST_CANCELLED);
        assertThat(http3Connection.awaitTermination(Duration.ofSeconds(5))).isTrue();
    }

    @Test
    void requestAfterShutdownNowShouldFail() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);

        // When
        http3Connection.shutdownNow();

        // Then
        assertThatThrownBy(() -> http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);
    }

    @Test
    void shutdownNowShouldCloseOwnQuicConnectionImmediately() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();

        // When
        http3Connection.shutdownNow();

        // Then
        verify(quicConnection, atLeastOnce()).close(eq((long) H3_NO_ERROR), anyString());
        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IOException.class);
    }

    @Test
    void shutdownNowWithoutRequestsShouldTerminate() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        mockQuicConnectionWithStreams(http3Connection, MOCK_HEADER);

        // When
        http3Connection.shutdownNow();

        // Then
        assertThat(http3Connection.isTerminated()).isTrue();
        verify(quicConnection).close(eq((long) H3_NO_ERROR), anyString());
    }

    @Test
    void shutdownNowShouldNotCloseQuicConnectionNotCreatedByIt() throws Exception {
        // Given
        QuicClientConnection externalQuicConnection = mock(QuicClientConnection.class);
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl(externalQuicConnection, false, Executors.newCachedThreadPool());

        // When
        http3Connection.shutdownNow();

        // Then
        assertThat(http3Connection.isTerminated()).isTrue();
        verify(externalQuicConnection, never()).close(anyLong(), any());
    }

    @Test
    void shutdownNowCalledTwiceShouldAbortOnlyOnce() throws Exception {
        // Given
        Http3ClientConnectionImpl http3Connection = new Http3ClientConnectionImpl("localhost", 4433);
        BlockingInputStream responseStream = mockQuicConnectionWithBlockingResponse(http3Connection);
        CompletableFuture<HttpResponse<String>> response = sendInBackground(http3Connection);
        responseStream.awaitReadBlocked();

        // When
        http3Connection.shutdownNow();
        http3Connection.shutdownNow();

        // Then
        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IOException.class);
        verify(blockingStreamMock, times(1)).resetStream(H3_REQUEST_CANCELLED);
        verify(quicConnection, times(1)).close(eq((long) H3_NO_ERROR), anyString());
    }
    //endregion

    //region helpers
    private HttpRequest dummyRequest() throws URISyntaxException {
        return HttpRequest.newBuilder()
                .uri(new URI("http://localhost"))
                .build();
    }

    private QuicStream createControlStream(Integer... additionalBytes) {
        QuicStream quicStream = mock(QuicStream.class);
        when(quicStream.isBidirectional()).thenReturn(false);
        when(quicStream.isUnidirectional()).thenReturn(true);
        when(quicStream.getStreamId()).thenReturn(3);

        //                                  stream type stream frame type
        byte[] data = ByteUtils.hexToBytes("00          04"
                // length (settings frame with 2 vars (01, 07) and additional data)
                + String.format("%02x", 4 + additionalBytes.length)
                // settings frame with at least 2 vars (01, 07) and whatever additional data is supplied
                + "01 00 07 0a");
        data = Arrays.copyOf(data, data.length + additionalBytes.length);
        for (int i = 0; i < additionalBytes.length; i++) {
            data[data.length - additionalBytes.length + i] = additionalBytes[i].byteValue();
        }
        when(quicStream.getInputStream()).thenReturn(new ByteArrayInputStream(data));
        return quicStream;
    }

    /**
     * Inserts a mock QuicConnection into the given Http3Connection object.
     * The mocked QuicConnection will return the given response bytes as output on the first bidirectional QuicStream
     * that is created on it (which is usually the request-response stream). The QPack decoder that is used to read
     * response headers will be mocked to return the given header frames contents. This reliefs the caller from duty to
     * assemble a complete and correct (QPack) header payload. As a consequence, the bytes specificied in the response
     * parameter can contain an empty header, provided the header frames contents contain the mandatory headers.
     *
     * @param http3Connection
     * @param response
     * @param headerFramesContents
     * @throws NoSuchFieldException
     * @throws IOException
     * @return
     */
    private QuicStream mockQuicConnectionWithStreams(Http3ClientConnection http3Connection, byte[] response, Map<String, String>... headerFramesContents) throws NoSuchFieldException, IOException {
        return mockQuicConnectionWithStreams(http3Connection, mock(OutputStream.class), response, headerFramesContents);
    }

    private QuicStream mockQuicConnectionWithStreams(Http3ClientConnection http3Connection, OutputStream requestOutputStream, byte[] response, Map<String, String>... headerFramesContents) throws NoSuchFieldException, IOException {
        quicConnection = mock(QuicClientConnection.class);
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("quicConnection"), quicConnection);

        QuicStream http3StreamMock = mock(QuicStream.class);
        when(quicConnection.createStream(anyBoolean())).thenReturn(http3StreamMock);
        // Create sink to send the http3 request bytes to.
        when(http3StreamMock.getOutputStream()).thenReturn(requestOutputStream);

        // Return given response on QuicStream's input stream
        when(http3StreamMock.getInputStream()).thenReturn(new ByteArrayInputStream(response));

        // To relief caller from duty to assemble a complete and correct (QPack) header payload, the qpackDecoder is
        // mocked to return decent headers.
        Decoder mockedQPackDecoder = mock(Decoder.class);
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("qpackDecoder"), mockedQPackDecoder);
        when(mockedQPackDecoder.decodeStream(any(InputStream.class))).thenAnswer(new Answer() {
            private int invocation = 0;
            @Override
            public Object answer(InvocationOnMock invocationOnMock) {
                Map<String, String> headers;
                if (headerFramesContents.length == 0) {
                    if (invocation == 0) {
                        headers = Map.of(":status", "200");
                    }
                    else {
                        headers = emptyMap();
                    }
                }
                else {
                    headers = headerFramesContents[invocation];
                }
                invocation++;
                return headers.entrySet().stream().collect(Collectors.toList());
            }
        });

        return http3StreamMock;
    }

    private QuicStream mockQuicConnectionWithStream(Http3ClientConnection http3Connection, InputStream inputStream) throws NoSuchFieldException, IOException {
        quicConnection = mock(QuicClientConnection.class);
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("quicConnection"), quicConnection);

        QuicStream http3StreamMock = mock(QuicStream.class);
        when(quicConnection.createStream(anyBoolean())).thenReturn(http3StreamMock);
        // Create sink to send the http3 request bytes to.
        when(http3StreamMock.getOutputStream()).thenReturn(mock(OutputStream.class));

        // Return given response on QuicStream's input stream
        when(http3StreamMock.getInputStream()).thenReturn(inputStream);

        return http3StreamMock;
    }

    /**
     * Like mockQuicConnectionWithStreams, but reading the response blocks until the returned stream is released (by
     * calling BlockingInputStream.release()).
     */
    private BlockingInputStream mockQuicConnectionWithBlockingResponse(Http3ClientConnection http3Connection) throws NoSuchFieldException, IOException {
        return mockQuicConnectionWithBlockingResponse(http3Connection, MOCK_HEADER, 0);
    }

    /**
     * Like mockQuicConnectionWithStreams, but reading the response blocks after blockAt bytes, until the returned stream
     * is released (by calling BlockingInputStream.release()).
     */
    private BlockingInputStream mockQuicConnectionWithBlockingResponse(Http3ClientConnection http3Connection, byte[] response, int blockAt) throws NoSuchFieldException, IOException {
        QuicStream http3StreamMock = mockQuicConnectionWithStreams(http3Connection, response);
        BlockingInputStream responseStream = new BlockingInputStream(response, blockAt);
        when(http3StreamMock.getInputStream()).thenReturn(responseStream);
        // Like a real QUIC stream, aborting reading lets a blocked read fail.
        doAnswer(invocation -> {
            responseStream.abort();
            return null;
        }).when(http3StreamMock).abortReading(anyLong());
        blockingStreamMock = http3StreamMock;
        return responseStream;
    }

    private CompletableFuture<HttpResponse<String>> sendInBackground(Http3ClientConnection http3Connection) {
        CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
        new Thread(() -> {
            try {
                response.complete(http3Connection.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()));
            }
            catch (Exception e) {
                response.completeExceptionally(e);
            }
        }).start();
        return response;
    }

    private static class BackgroundTask<T> {
        final Thread thread;
        final CompletableFuture<T> result;

        BackgroundTask(Thread thread, CompletableFuture<T> result) {
            this.thread = thread;
            this.result = result;
        }
    }

    private BackgroundTask<Void> connectInBackground(Http3ClientConnection http3Connection) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                http3Connection.connect();
                result.complete(null);
            }
            catch (Exception e) {
                result.completeExceptionally(e);
            }
        });
        thread.start();
        return new BackgroundTask<>(thread, result);
    }

    /**
     * Let connect wait until CountDownLatch is triggered.
     * @param quicConnection
     * @param connecting  CountDownLatch that is signalled when starting the (mock) connect
     * @param released    CountDownLatch this is waited on before finishing the (mock) connect
     * @throws IOException
     */
    private void blockQuicConnect(QuicClientConnection quicConnection, CountDownLatch connecting, CountDownLatch released) throws IOException {
        doAnswer(invocation -> {
            connecting.countDown();
            assertThat(released.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(quicConnection).connect();
    }

    /**
     * Starts awaitTermination in a separate thread and returns once that thread is actually waiting (or has finished).
     */
    private FutureTask<Boolean> awaitTerminationInBackground(Http3ClientConnectionImpl http3Connection, Duration duration) throws InterruptedException {
        FutureTask<Boolean> termination = new FutureTask<>(() -> http3Connection.awaitTermination(duration));
        Thread waiter = new Thread(termination);
        waiter.start();
        long deadline = System.currentTimeMillis() + 5_000;
        Thread.State state;
        do {
            Thread.sleep(1);
            state = waiter.getState();
        }
        while (state != Thread.State.TIMED_WAITING && state != Thread.State.TERMINATED && System.currentTimeMillis() < deadline);
        return termination;
    }

    /**
     * Signals the condition awaitTermination waits on, without any request having completed.
     */
    private void wakeUpAwaitTermination(Http3ClientConnectionImpl http3Connection) throws Exception {
        ReentrantLock lock = (ReentrantLock) new FieldReader(http3Connection, Http3ClientConnectionImpl.class, "operationCountLock").read();
        Condition condition = (Condition) new FieldReader(http3Connection, Http3ClientConnectionImpl.class, "operationCountCondition").read();
        lock.lock();
        try {
            condition.signalAll();
        }
        finally {
            lock.unlock();
        }
    }

    private QuicClientConnection mockQuicConnection(Http3ClientConnection http3Connection) throws NoSuchFieldException, IOException {
        QuicClientConnection quicConnection = mock(QuicClientConnection.class);
        FieldSetter.setField(http3Connection, Http3ConnectionImpl.class.getDeclaredField("quicConnection"), quicConnection);

        QuicStream http3StreamMock = mock(QuicStream.class);
        when(quicConnection.createStream(anyBoolean())).thenReturn(http3StreamMock);
        // Create sink to send the http3 request bytes to.
        when(http3StreamMock.getOutputStream()).thenReturn(mock(OutputStream.class));

        return quicConnection;
    }

    private QuicStream mockBidirectionalQuicStream(int streamId, byte[] data) {
        QuicStream quicStream = mock(QuicStream.class);
        when(quicStream.isBidirectional()).thenReturn(true);
        when(quicStream.isUnidirectional()).thenReturn(false);
        when(quicStream.getStreamId()).thenReturn(streamId);
        if (data != null) {
            when(quicStream.getInputStream()).thenReturn(new ByteArrayInputStream(data));
        }
        return quicStream;
    }

    private void verifyClosedWith(QuicClientConnection quicConnection, long errorCode) {
        ArgumentCaptor<Long> errorCodeCaptor = ArgumentCaptor.forClass(Long.class);
        verify(quicConnection, atLeastOnce()).close(errorCodeCaptor.capture(), any());
        assertThat(errorCodeCaptor.getValue()).isEqualTo(errorCode);
    }

    private void verifyNotClosed(QuicClientConnection quicConnection) {
        verify(quicConnection, never()).close(anyLong(), any());
    }

    private void verifyStreamError(QuicStream quicStream, long errorCode) throws IOException {
        ArgumentCaptor<Long> errorCodeCaptor = ArgumentCaptor.forClass(Long.class);
        verify(quicStream, atLeastOnce()).resetStream(errorCodeCaptor.capture());
        assertThat(errorCodeCaptor.getValue()).isEqualTo(errorCode);
    }

    private Http3ClientConnectionImpl createConnectionWithMaxHeaderSizeProperty(String value) throws IOException {
        String original = System.getProperty("jdk.http.maxHeaderSize");
        try {
            System.setProperty("jdk.http.maxHeaderSize", value);
            return new Http3ClientConnectionImpl("localhost", 4433);
        }
        finally {
            if (original != null) {
                System.setProperty("jdk.http.maxHeaderSize", original);
            }
            else {
                System.clearProperty("jdk.http.maxHeaderSize");
            }
        }
    }

    private Http3ClientConnectionImpl createConnectionWithMaxBodySizeProperty(String value) throws IOException {
        String property = "tech.kwik.flupke.client.maxResponseSize";
        String original = System.getProperty(property);
        try {
            System.setProperty(property, value);
            return new Http3ClientConnectionImpl("localhost", 4433);
        }
        finally {
            if (original != null) {
                System.setProperty(property, original);
            }
            else {
                System.clearProperty(property);
            }
        }
    }

    private byte[] responseWithDataFrameOfSize(int dataPayloadLength) {
        // Headers frame content is irrelevant, as the mock decoder will produce the headers
        ByteBuffer buffer = ByteBuffer.allocate(3 + 1 + 4 + dataPayloadLength);
        buffer.put(new byte[] { 0x01, 0x01, 0x00 });  // Headers frame, length 1
        buffer.put((byte) 0x00);  // type Data Frame
        buffer.putInt(0x80000000 | dataPayloadLength);  // payload length as 4-byte variable length integer
        while (buffer.hasRemaining()) {
            buffer.put((byte) 'a');
        }
        return buffer.array();
    }

    private byte[] responseWithHeadersFrameOfSize(int headersPayloadLength) {
        // Headers frame content is irrelevant, as the mock decoder will produce the headers
        ByteBuffer buffer = ByteBuffer.allocate(1 + 4 + headersPayloadLength + 3);
        buffer.put((byte) 0x01);  // type Headers Frame
        buffer.putInt(0x80000000 | headersPayloadLength);  // payload length as 4-byte variable length integer
        buffer.position(buffer.position() + headersPayloadLength);
        buffer.put(new byte[] { 0x00, 0x01, 0x23 });  // Data frame, length 1, '#'
        return buffer.array();
    }

    /**
     * Input stream that returns the first blockAt bytes of the given data right away, but blocks when reading beyond
     * that point, until the stream is released.
     */
    private static class BlockingInputStream extends InputStream {
        private final InputStream delegate;
        private final int blockAt;
        private int position;
        private final CountDownLatch readBlocked = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile boolean aborted;

        BlockingInputStream(byte[] data) {
            this(data, 0);
        }

        BlockingInputStream(byte[] data, int blockAt) {
            delegate = new ByteArrayInputStream(data);
            this.blockAt = blockAt;
        }

        void awaitReadBlocked() throws InterruptedException {
            assertThat(readBlocked.await(5, TimeUnit.SECONDS)).isTrue();
        }

        void release() {
            released.countDown();
        }

        void abort() {
            aborted = true;
            released.countDown();
        }

        @Override
        public int read() throws IOException {
            if (position >= blockAt) {
                waitUntilReleased();
            }
            int result = delegate.read();
            if (result >= 0) {
                position++;
            }
            return result;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (position >= blockAt) {
                waitUntilReleased();
            }
            else {
                len = Math.min(len, blockAt - position);
            }
            int count = delegate.read(b, off, len);
            if (count > 0) {
                position += count;
            }
            return count;
        }

        private void waitUntilReleased() throws IOException {
            readBlocked.countDown();
            try {
                if (!released.await(5, TimeUnit.SECONDS)) {
                    throw new IOException("test stream not released");
                }
            }
            catch (InterruptedException e) {
                throw new InterruptedIOException();
            }
            if (aborted) {
                throw new IOException("Stream closed");
            }
        }
    }

    private class NoOpEncoder implements Encoder {
        @Override
        public ByteBuffer compressHeaders(List<Map.Entry<String, String>> headers) {
            mockEncoderCompressedHeaders = headers;
            return ByteBuffer.wrap(new byte[0]);
        }
    }

    /**
     * Body subscriber that counts terminal signals; it either requests all data, or none at all.
     */
    private static class TerminalSignalCountingSubscriber implements HttpResponse.BodySubscriber<Void> {
        private final boolean requestData;
        private final CompletableFuture<Void> body = new CompletableFuture<>();
        final AtomicInteger onCompleteCount = new AtomicInteger();
        final AtomicInteger onErrorCount = new AtomicInteger();
        volatile Throwable error;

        TerminalSignalCountingSubscriber(boolean requestData) {
            this.requestData = requestData;
        }

        @Override
        public CompletionStage<Void> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (requestData) {
                subscription.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
        }

        @Override
        public void onError(Throwable throwable) {
            error = throwable;
            onErrorCount.incrementAndGet();
            body.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            onCompleteCount.incrementAndGet();
            body.complete(null);
        }
    }
    //endregion
}
