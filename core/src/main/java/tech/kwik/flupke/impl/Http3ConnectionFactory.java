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

import tech.kwik.core.concurrent.DaemonThreadFactory;
import tech.kwik.flupke.Http3Client;
import tech.kwik.flupke.Http3ClientConnection;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static tech.kwik.flupke.Http3ClientConnection.DEFAULT_CONNECT_TIMEOUT;
import static tech.kwik.flupke.Http3ClientConnection.DEFAULT_HTTP3_PORT;


public class Http3ConnectionFactory {

    private final Http3Client http3Client;
    private final boolean datagramEnabled;
    private final boolean reliableStreamResetEnabled;
    private final Map<UdpAddress, Http3ClientConnection> connections;
    protected Executor executor;
    private volatile boolean shuttingDown;

    public Http3ConnectionFactory(Http3Client http3Client, boolean datagramEnabled, boolean reliableStreamResetEnabled, Executor executor) {
        this.http3Client = http3Client;
        this.datagramEnabled = datagramEnabled;
        this.reliableStreamResetEnabled = reliableStreamResetEnabled;
        connections = new ConcurrentHashMap<>();
        this.executor = Objects.requireNonNull(executor);
    }

    public Http3ClientConnection getConnection(HttpRequest request) throws IOException {
        return getConnection(request, true);
    }

    /**
     * Returns an HTTP/3 connection for a given server address, specified by the given request object.
     * A managed connection is cached, might be returned by successive calls for the same server address and will be
     * properly closed when this client is closed.
     * An unmanaged connection is not cached and will not be closed by this client; it uses its own executor, so it is
     * not affected by this client being closed.
     * When this method returns a newly created HTTP/3 connection, is it not yet connected.
     * @param request
     * @param managed   whether a managed or unmanaged connection must be returned
     * @return          a newly created (not connected) or a cached HTTP/3 connection
     * @throws IOException
     */
    public Http3ClientConnection getConnection(HttpRequest request, boolean managed) throws IOException {
        int port = request.uri().getPort();
        if (port <= 0) {
            port = DEFAULT_HTTP3_PORT;
        }
        UdpAddress address = new UdpAddress(request.uri().getHost(), port);

        checkNotShuttingDown();
        try {
            Http3ClientConnection connection;
            if (managed) {
                connection = connections.computeIfAbsent(address, addr -> createConnection(addr, executor));
                // Shutdown might have started while the connection was being created, in which case shutdown may not
                // have seen it. Because the flag is set before shutdown iterates over the connections, either shutdown
                // sees the connection, or the flag is seen here (or both, which is harmless, as shutdown is idempotent).
                if (shuttingDown) {
                    connection.shutdown();
                    throw new IOException("closed");
                }
            }
            else {
                // Daemon threads of a cached thread pool end when idle, so this executor needs no explicit shutdown.
                ExecutorService unmanagedExecutor = Executors.newCachedThreadPool(new DaemonThreadFactory("http3-unmanaged"));
                connection = createConnection(address, unmanagedExecutor);
            }
            return connection;
        }
        catch (UncheckedIOException error) {
            throw error.getCause();
        }
    }
    
    private Http3ClientConnection createConnection(UdpAddress address, Executor executor) throws UncheckedIOException {
        Http3ClientConnection http3Connection;
        try {
            Duration connectTimeout = http3Client.connectTimeout().orElse(DEFAULT_CONNECT_TIMEOUT);
            http3Connection = new Http3ClientConnectionImpl(address.host, address.port, connectTimeout, http3Client,
                    http3Client.getDatagramSocketFactory(), datagramEnabled, reliableStreamResetEnabled, executor, http3Client.getLogger());
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (http3Client.receiveBufferSize().isPresent()) {
            http3Connection.setReceiveBufferSize(http3Client.receiveBufferSize().get());
        }
        return http3Connection;
    }

    public void discard(Http3ClientConnection http3Connection) {
        http3Connection.shutdownNow();
        // Removes the entry only if it still maps to the given connection (atomically), so a connection that replaced
        // the discarded one in the meantime is never removed.
        connections.values().remove(http3Connection);
    }

    /**
     * Shuts down all connections created by this factory; after this method is called, no new connections can be
     * obtained from this factory.
     */
    public void shutdown() {
        shuttingDown = true;
        connections.values().forEach(c -> c.shutdown());
    }

    /**
     * Like {@link #shutdown()}, but also aborts the requests that are in progress on the managed connections.
     */
    public void shutdownNow() {
        shuttingDown = true;
        connections.values().forEach(Http3ClientConnection::shutdownNow);
    }

    private void checkNotShuttingDown() throws IOException {
        if (shuttingDown) {
            throw new IOException("closed");
        }
    }

    /**
     * Blocks until all managed connections have terminated after a shutdown request, or the given duration elapses,
     * or the current thread is interrupted, whichever happens first.
     * @param duration  the maximum time to wait
     * @return  true if this factory has been shut down and all managed connections have terminated, false otherwise
     *          (which is also the case when shutdown hasn't been called before or during this call)
     * @throws InterruptedException  if interrupted while waiting
     */
    public boolean awaitTermination(Duration duration) throws InterruptedException {
        long totalNanos = duration.toNanos();
        long start = System.nanoTime();
        boolean result = true;
        Collection<Http3ClientConnection> terminating = this.connections.values();
        for (Http3ClientConnection connection: terminating) {
            // Computed as difference of elapsed time to avoid overflow; when time is up, a non-positive duration is
            // passed, so the connection is still checked (without waiting) for having terminated.
            long remainingNanos = totalNanos - (System.nanoTime() - start);
            boolean terminated = connection.awaitTermination(Duration.ofNanos(remainingNanos));
            if (! terminated) {
                result = false;
            }
        }
        // Without shutdown, there is no termination, even if there are no connections (yet).
        return result && shuttingDown;
    }

    /**
     * Returns whether this factory has been shut down and all managed connections have terminated.
     * @return true if this factory has been shut down and all managed connections have terminated
     */
    public boolean isTerminated() {
        return shuttingDown && connections.values().stream().allMatch(Http3ClientConnection::isTerminated);
    }

    static class UdpAddress {
        String host;
        int port;

        public UdpAddress(String host, int port) {
            this.host = host;
            this.port = port;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            UdpAddress that = (UdpAddress) o;
            return port == that.port &&
                    Objects.equals(host, that.host);
        }

        @Override
        public int hashCode() {
            return Objects.hash(host, port);
        }
    }

}
