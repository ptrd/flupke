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

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import tech.kwik.flupke.impl.Http3ClientConnectionImpl;
import tech.kwik.flupke.impl.Http3ConnectionFactory;
import tech.kwik.flupke.test.FieldSetter;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;


public class Http3ClientTest {

    //region client configuration
    @Test
    public void followRedirectsIsNever() {
        HttpClient httpClient = Http3Client.newHttpClient();

        assertThat(httpClient.followRedirects()).isEqualTo(HttpClient.Redirect.NEVER);
    }
    //endregion

    //region connection timeout
    @Test
    public void testSendTimesOutIfNoConnection() throws Exception {

        HttpClient httpClient = new Http3ClientBuilder()
                .connectTimeout(Duration.ofMillis(100))
                .build();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(new URI("http://localhost:4433"))
                .build();

        Instant start = Instant.now();

        assertThatThrownBy(
                () -> httpClient.send(request, null))
                .isInstanceOf(ConnectException.class);

        Instant finished = Instant.now();
        assertThat(Duration.between(start, finished).toMillis()).isLessThan(500);
    }

    @Test
    @Disabled("test ignored because it takes too long")
    public void testDefaultConnectionTimeout() throws Exception {
        HttpClient httpClient = new Http3ClientBuilder()
                .disableCertificateCheck()
                .build();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(new URI("http://localhost:5896"))
                .build();

        Instant start = Instant.now();

        assertThatThrownBy(
                () -> httpClient.send(request, null))
                .isInstanceOf(ConnectException.class);

        Instant finished = Instant.now();
        assertThat(Duration.between(start, finished).toSeconds()).isGreaterThanOrEqualTo(5);
    }
    //endregion

    //region sendAsync error handling
    @Test
    public void sendAsyncShouldThrowWhenGettingFutureResultIfSendFails() throws Exception {
        Http3Client httpClient = (Http3Client) new Http3ClientBuilder().build();
        Http3ClientConnectionImpl http3Connection = createMockHttp3Connection(httpClient);
        doThrow(new IOException("something went wrong during request/response"))
                .when(http3Connection).sendAsync(any(), any(), any());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(new URI("http://localhost:4433"))
                .build();

        CompletableFuture<HttpResponse<String>> httpResponseFuture = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        assertThatThrownBy(
                () -> httpResponseFuture.get())
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IOException.class)
                .hasMessageContaining("something went wrong during request/response");
    }

    @Test
    public void sendAsyncShouldThrowWhenGettingFutureResultIfRuntimeExceptionOccurs() throws Exception {
        Http3Client httpClient = (Http3Client) new Http3ClientBuilder().build();
        Http3ClientConnectionImpl http3Connection = createMockHttp3Connection(httpClient);
        doThrow(new RuntimeException("something went wrong during request/response"))
                .when(http3Connection).sendAsync(any(), any(), any());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(new URI("http://localhost:4433"))
                .build();

        CompletableFuture<HttpResponse<String>> httpResponseFuture = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        assertThatThrownBy(
                () -> httpResponseFuture.get())
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(RuntimeException.class)
                .hasMessageContaining("something went wrong during request/response");
    }
    //endregion

    //region shutdown and termination
    @Test
    public void newClientIsNotTerminated() {
        Http3Client httpClient = (Http3Client) Http3Client.newHttpClient();

        assertThat(httpClient.isTerminated()).isFalse();
    }

    @Test
    public void closedClientIsTerminated() {
        Http3Client httpClient = (Http3Client) Http3Client.newHttpClient();

        httpClient.close();

        assertThat(httpClient.isTerminated()).isTrue();
    }

    @Test
    public void clientIsTerminatedAfterShutdownNow() {
        Http3Client httpClient = (Http3Client) Http3Client.newHttpClient();

        httpClient.shutdownNow();

        assertThat(httpClient.isTerminated()).isTrue();
    }
    //endregion

    //region executor
    @Test
    public void closeDoesNotShutdownExternallySuppliedExecutor() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Http3Client httpClient = (Http3Client) Http3Client.newBuilder().executor(executor).build();

        httpClient.close();

        assertThat(httpClient.isTerminated()).isTrue();
        assertThat(executor.isShutdown()).isFalse();
        executor.shutdown();
    }

    @Test
    public void shutdownNowDoesNotShutdownExternallySuppliedExecutor() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Http3Client httpClient = (Http3Client) Http3Client.newBuilder().executor(executor).build();

        httpClient.shutdownNow();

        assertThat(executor.isShutdown()).isFalse();
        executor.shutdown();
    }

    @Test
    public void sendAsyncUsesExternallySuppliedExecutor() throws Exception {
        AtomicInteger executeCount = new AtomicInteger();
        HttpClient httpClient = Http3Client.newBuilder()
                .executor(task -> {
                    executeCount.incrementAndGet();
                    task.run();
                })
                .build();
        Http3ConnectionFactory http3ConnectionFactory = mock(Http3ConnectionFactory.class);
        when(http3ConnectionFactory.getConnection(any(HttpRequest.class))).thenThrow(new IOException("no connection"));
        FieldSetter.setField(httpClient, Http3Client.class.getDeclaredField("http3ConnectionFactory"), http3ConnectionFactory);

        CompletableFuture<HttpResponse<String>> response = httpClient.sendAsync(
                HttpRequest.newBuilder().uri(new URI("https://localhost:4433")).build(), HttpResponse.BodyHandlers.ofString());

        assertThatThrownBy(() -> response.get()).isInstanceOf(ExecutionException.class);
        assertThat(executeCount.get()).isEqualTo(1);
    }
    //endregion

    //region cached connection that cannot be connected
    @Test
    public void sendShouldUseNewConnectionWhenCachedConnectionCannotBeConnected() throws Exception {
        // Given
        Http3Client httpClient = (Http3Client) new Http3ClientBuilder().build();
        Http3ConnectionFactory connectionFactory = mockConnectionFactory(httpClient);
        Http3ClientConnection closedConnection = mockConnectionThatCannotBeConnected();
        Http3ClientConnection newConnection = mock(Http3ClientConnection.class);
        when(connectionFactory.getConnection(any(HttpRequest.class))).thenReturn(closedConnection, newConnection);

        // When
        httpClient.send(dummyRequest(), HttpResponse.BodyHandlers.ofString());

        // Then
        verify(connectionFactory).discard(closedConnection);
        verify(newConnection).connect();
        verify(newConnection).send(any(HttpRequest.class), any());
        verify(closedConnection, never()).send(any(HttpRequest.class), any());
    }

    @Test
    public void otherIllegalStateExceptionWhenConnectingShouldBePropagatedWithoutDiscardingConnection() throws Exception {
        // Given
        Http3Client httpClient = (Http3Client) new Http3ClientBuilder().build();
        Http3ConnectionFactory connectionFactory = mockConnectionFactory(httpClient);
        Http3ClientConnection connection = mock(Http3ClientConnection.class);
        doThrow(new IllegalStateException("Cannot send early data without session ticket")).when(connection).connect();
        when(connectionFactory.getConnection(any(HttpRequest.class))).thenReturn(connection);

        // When
        assertThatThrownBy(() -> httpClient.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                // Then
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot send early data without session ticket");
        verify(connectionFactory, never()).discard(any());
        verify(connectionFactory, times(1)).getConnection(any(HttpRequest.class));
    }

    @Test
    public void illegalStateExceptionWithoutMessageWhenConnectingShouldBePropagatedWithoutDiscardingConnection() throws Exception {
        // Given
        Http3Client httpClient = (Http3Client) new Http3ClientBuilder().build();
        Http3ConnectionFactory connectionFactory = mockConnectionFactory(httpClient);
        Http3ClientConnection connection = mock(Http3ClientConnection.class);
        doThrow(new IllegalStateException()).when(connection).connect();
        when(connectionFactory.getConnection(any(HttpRequest.class))).thenReturn(connection);

        // When
        assertThatThrownBy(() -> httpClient.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                // Then
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(null);
        verify(connectionFactory, never()).discard(any());
        verify(connectionFactory, times(1)).getConnection(any(HttpRequest.class));
    }

    @Test
    public void whenNewConnectionCannotBeConnectedEitherExceptionShouldBePropagatedWithoutFurtherRetries() throws Exception {
        // Given
        Http3Client httpClient = (Http3Client) new Http3ClientBuilder().build();
        Http3ConnectionFactory connectionFactory = mockConnectionFactory(httpClient);
        Http3ClientConnection closedConnection = mockConnectionThatCannotBeConnected();
        Http3ClientConnection newConnection = mockConnectionThatCannotBeConnected();
        when(connectionFactory.getConnection(any(HttpRequest.class))).thenReturn(closedConnection, newConnection);

        // When
        assertThatThrownBy(() -> httpClient.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                // Then
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot connect");
        verify(connectionFactory, times(2)).getConnection(any(HttpRequest.class));
        verify(connectionFactory).discard(closedConnection);
        verify(connectionFactory, never()).discard(newConnection);
    }

    @Test
    public void whenNoNewConnectionCanBeObtainedAfterDiscardingIOExceptionShouldBePropagated() throws Exception {
        // Given
        Http3Client httpClient = (Http3Client) new Http3ClientBuilder().build();
        Http3ConnectionFactory connectionFactory = mockConnectionFactory(httpClient);
        Http3ClientConnection closedConnection = mockConnectionThatCannotBeConnected();
        when(connectionFactory.getConnection(any(HttpRequest.class)))
                .thenReturn(closedConnection)
                .thenThrow(new IOException("closed"));

        // When
        assertThatThrownBy(() -> httpClient.send(dummyRequest(), HttpResponse.BodyHandlers.ofString()))
                // Then
                .isInstanceOf(IOException.class)
                .hasMessage("closed");
        verify(connectionFactory).discard(closedConnection);
    }
    //endregion

    //region helpers
    private Http3ClientConnectionImpl createMockHttp3Connection(Http3Client httpClient) throws Exception {
        Http3ConnectionFactory http3ConnectionFactory = mock(Http3ConnectionFactory.class);
        Http3ClientConnectionImpl http3Connection = mock(Http3ClientConnectionImpl.class);
        when(http3ConnectionFactory.getConnection(any(HttpRequest.class))).thenReturn(http3Connection);
        FieldSetter.setField(httpClient, Http3Client.class.getDeclaredField("http3ConnectionFactory"), http3ConnectionFactory);
        return http3Connection;
    }

    private Http3ConnectionFactory mockConnectionFactory(Http3Client httpClient) throws Exception {
        Http3ConnectionFactory http3ConnectionFactory = mock(Http3ConnectionFactory.class);
        FieldSetter.setField(httpClient, Http3Client.class.getDeclaredField("http3ConnectionFactory"), http3ConnectionFactory);
        return http3ConnectionFactory;
    }

    private Http3ClientConnection mockConnectionThatCannotBeConnected() throws IOException {
        Http3ClientConnection connection = mock(Http3ClientConnection.class);
        // Same message as Kwik's QuicClientConnectionImpl uses when connect is called on a connection that is not new.
        doThrow(new IllegalStateException("Cannot connect a connection that is in state Closed")).when(connection).connect();
        return connection;
    }

    private HttpRequest dummyRequest() throws Exception {
        return HttpRequest.newBuilder().uri(new URI("https://localhost:4433")).build();
    }
    //endregion
}
