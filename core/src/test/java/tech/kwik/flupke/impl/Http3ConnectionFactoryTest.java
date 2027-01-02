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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import tech.kwik.flupke.Http3Client;
import tech.kwik.flupke.Http3ClientConnection;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class Http3ConnectionFactoryTest {

    private Http3ConnectionFactory connectionFactory;

    @BeforeEach
    public void setupObjectUnderTest() {
        connectionFactory = new Http3ConnectionFactory((Http3Client) Http3Client.newHttpClient(), false, false, Executors.newCachedThreadPool());
    }

    @Test
    public void requestsForSameAddressReuseConnection() throws Exception {
        HttpRequest request1 = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        HttpRequest request2 = HttpRequest.newBuilder().uri(new URI("http://localhost:433/whatever.html")).build();

        Http3ClientConnection connection1 = connectionFactory.getConnection(request1);
        Http3ClientConnection connection2 = connectionFactory.getConnection(request2);

        assertThat(connection1).isSameAs(connection2);
    }

    @Test
    public void requestsToDifferentServersDontReuseConnection() throws Exception {
        HttpRequest request1 = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        HttpRequest request2 = HttpRequest.newBuilder().uri(new URI("http://www.developer.com:433/whatever.html")).build();

        Http3ClientConnection connection1 = connectionFactory.getConnection(request1);
        Http3ClientConnection connection2 = connectionFactory.getConnection(request2);

        assertThat(connection1).isNotSameAs(connection2);
    }

    @Test
    public void requestsToDifferentPortsDontReuseConnection() throws Exception {
        HttpRequest request1 = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        HttpRequest request2 = HttpRequest.newBuilder().uri(new URI("http://localhost:80/whatever.html")).build();

        Http3ClientConnection connection1 = connectionFactory.getConnection(request1);
        Http3ClientConnection connection2 = connectionFactory.getConnection(request2);

        assertThat(connection1).isNotSameAs(connection2);
    }

    @Test
    public void invalidHostnameThrowsCheckedException() throws Exception {
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("https://www.doeshopefullystillnotexist.com/")).build();

        assertThatThrownBy(
                () -> connectionFactory.getConnection(request)
        ).isInstanceOf(IOException.class);
    }

    @Test
    @Disabled("test ignored because it takes too long")
    public void testDefaultConnectionTimeout() throws Exception {
        // Given
        Http3ConnectionFactory connectionFactory = new Http3ConnectionFactory((Http3Client) Http3Client.newHttpClient(), false, false, null);
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:61482/index.html")).build();
        Http3ClientConnection connection = connectionFactory.getConnection(request);

        Instant start = Instant.now();
        assertThatThrownBy(
                // When
                () -> connection.connect())
                .isInstanceOf(IOException.class);
        Instant finished = Instant.now();

        // Then
        assertThat(Duration.between(start, finished).toSeconds()).isGreaterThanOrEqualTo(5);
    }

    @Test
    public void unmanagedConnectionDoesNotReplaceCachedConnection() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        Http3ClientConnection managedConnection = connectionFactory.getConnection(request, true);

        // When
        Http3ClientConnection unmanagedConnection = connectionFactory.getConnection(request, false);

        // Then
        assertThat(unmanagedConnection).isNotSameAs(managedConnection);
        assertThat(connectionFactory.getConnection(request, true)).isSameAs(managedConnection);
    }


    @Test
    public void unmanagedConnectionIsNotCached() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();

        // When
        Http3ClientConnection unmanagedConnection = connectionFactory.getConnection(request, false);

        // Then
        Http3ClientConnection managedConnection = connectionFactory.getConnection(request, true);
        assertThat(managedConnection).isNotSameAs(unmanagedConnection);
    }

    @Test
    public void unmanagedConnectionsAreAlwaysNew() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();

        // When
        Http3ClientConnection connection1 = connectionFactory.getConnection(request, false);
        Http3ClientConnection connection2 = connectionFactory.getConnection(request, false);

        // Then
        assertThat(connection1).isNotSameAs(connection2);
    }

    @Test
    public void afterShutdownNoNewConnectionCanBeObtained() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();

        // When
        connectionFactory.shutdown();

        // Then
        assertThatThrownBy(() -> connectionFactory.getConnection(request)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> connectionFactory.getConnection(request, true)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> connectionFactory.getConnection(request, false)).isInstanceOf(IOException.class);
    }

    @Test
    public void afterShutdownExistingConnectionCannotBeObtained() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        connectionFactory.getConnection(request);

        // When
        connectionFactory.shutdown();

        // Then
        assertThatThrownBy(() -> connectionFactory.getConnection(request)).isInstanceOf(IOException.class);
    }

    @Test
    public void afterShutdownAwaitTerminationDoesNotBlockOnRequestAfterShutdown() throws Exception {
        // Given
        HttpRequest request1 = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        HttpRequest request2 = HttpRequest.newBuilder().uri(new URI("http://localhost:80/index.html")).build();
        connectionFactory.getConnection(request1);
        connectionFactory.shutdown();

        // When
        assertThatThrownBy(() -> connectionFactory.getConnection(request2)).isInstanceOf(IOException.class);

        // Then
        assertThat(connectionFactory.awaitTermination(Duration.ofMillis(100))).isTrue();
    }

    @Test
    public void withoutShutdownAwaitTerminationReturnsFalse() throws Exception {
        assertThat(connectionFactory.awaitTermination(Duration.ofMillis(10))).isFalse();
    }

    @Test
    public void afterShutdownAwaitTerminationWithoutConnectionsReturnsTrue() throws Exception {
        // When
        connectionFactory.shutdown();

        // Then
        assertThat(connectionFactory.awaitTermination(Duration.ofMillis(10))).isTrue();
    }

    @Test
    public void withoutShutdownIsTerminatedReturnsFalse() throws Exception {
        assertThat(connectionFactory.isTerminated()).isFalse();
    }

    @Test
    public void afterShutdownWithIdleConnectionIsTerminatedReturnsTrue() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        connectionFactory.getConnection(request);

        // When
        connectionFactory.shutdown();

        // Then
        assertThat(connectionFactory.isTerminated()).isTrue();
    }

    @Test
    public void shutdownNowShutsDownManagedConnectionsAndRefusesNewOnes() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        Http3ClientConnection connection = connectionFactory.getConnection(request);

        // When
        connectionFactory.shutdownNow();

        // Then
        assertThat(connection.isTerminated()).isTrue();
        assertThat(connectionFactory.isTerminated()).isTrue();
        assertThatThrownBy(() -> connectionFactory.getConnection(request)).isInstanceOf(IOException.class);
    }

    @Test
    public void shutdownNowDoesNotAffectUnmanagedConnections() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        Http3ClientConnection unmanagedConnection = connectionFactory.getConnection(request, false);

        // When
        connectionFactory.shutdownNow();

        // Then
        assertThat(unmanagedConnection.isTerminated()).isFalse();
    }

    @Test
    public void afterDiscardingConnectionNewConnectionIsCreatedForSameAddress() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        Http3ClientConnection discardedConnection = connectionFactory.getConnection(request);

        // When
        connectionFactory.discard(discardedConnection);

        // Then
        Http3ClientConnection newConnection = connectionFactory.getConnection(request);
        assertThat(newConnection).isNotSameAs(discardedConnection);
        assertThat(connectionFactory.getConnection(request)).isSameAs(newConnection);
    }

    @Test
    public void discardedConnectionIsShutDown() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        Http3ClientConnection connection = connectionFactory.getConnection(request);

        // When
        connectionFactory.discard(connection);

        // Then
        assertThat(connection.isTerminated()).isTrue();
    }

    @Test
    public void discardingConnectionDoesNotAffectConnectionsToOtherAddresses() throws Exception {
        // Given
        HttpRequest request1 = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        HttpRequest request2 = HttpRequest.newBuilder().uri(new URI("http://localhost:80/index.html")).build();
        Http3ClientConnection connection1 = connectionFactory.getConnection(request1);
        Http3ClientConnection connection2 = connectionFactory.getConnection(request2);

        // When
        connectionFactory.discard(connection1);

        // Then
        assertThat(connectionFactory.getConnection(request2)).isSameAs(connection2);
        assertThat(connection2.isTerminated()).isFalse();
    }

    @Test
    public void discardingUnmanagedConnectionDoesNotRemoveManagedConnectionForSameAddress() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        Http3ClientConnection managedConnection = connectionFactory.getConnection(request, true);
        Http3ClientConnection unmanagedConnection = connectionFactory.getConnection(request, false);

        // When
        connectionFactory.discard(unmanagedConnection);

        // Then
        assertThat(connectionFactory.getConnection(request)).isSameAs(managedConnection);
        assertThat(managedConnection.isTerminated()).isFalse();
    }

    @Test
    public void discardingConnectionAgainDoesNotRemoveConnectionThatReplacedIt() throws Exception {
        // Given
        HttpRequest request = HttpRequest.newBuilder().uri(new URI("http://localhost:433/index.html")).build();
        Http3ClientConnection discardedConnection = connectionFactory.getConnection(request);
        connectionFactory.discard(discardedConnection);
        Http3ClientConnection newConnection = connectionFactory.getConnection(request);

        // When
        connectionFactory.discard(discardedConnection);

        // Then
        assertThat(connectionFactory.getConnection(request)).isSameAs(newConnection);
        assertThat(newConnection.isTerminated()).isFalse();
    }
}
