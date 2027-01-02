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
package tech.kwik.flupke;

import java.io.IOException;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;

public interface Http3Connection {

    /**
     * HTTP/3 extension method: allow registration of a new unidirectional stream type.
     * https://www.rfc-editor.org/rfc/rfc9114.html#name-extensions-to-http-3
     * "Extensions are permitted to use (...) new unidirectional stream types (Section 6.2)."
     * @param streamType
     * @param handler
     */
    void registerUnidirectionalStreamType(long streamType, Consumer<HttpStream> handler);

    /**
     * Register handler for receiving HTTP Datagrams.
     * See https://www.rfc-editor.org/rfc/rfc9297
     * @param streamId  the ID of the client-initiated bidirectional stream that the received datagrams are associated with.
     * @param handler
     */
    void registerDatagramHandler(Long streamId, Consumer<byte[]> handler);

    /**
     * Remove the handler for receiving HTTP Datagrams that was registered for the given stream ID, if any.
     * Datagrams subsequently received for this stream ID will be passed to the default handler (if set).
     * @param streamId  the ID of the client-initiated bidirectional stream the handler was registered for.
     */
    void unregisterDatagramHandler(Long streamId);

    /**
     * Register a fallback handler for receiving HTTP Datagrams that have no handler registered yet for a particular stream ID.
     * The handler receives the stream ID (full stream ID, not quarter stream ID) and the datagram payload.
     * See https://www.rfc-editor.org/rfc/rfc9297
     */
    void registerDefaultDatagramHandler(BiFunction<Long, byte[], Boolean> handler);

    /**
     * HTTP/3 extension method: create a new unidirectional stream for the given stream type.
     * The data that is sent on this stream is not framed in HTTP/3 frames. The stream type is sent in conformance with
     * the HTTP/3 specification.
     * https://www.rfc-editor.org/rfc/rfc9114.html#name-extensions-to-http-3
     * "Extensions are permitted to use (...) new unidirectional stream types (Section 6.2)."
     * @param streamType  the stream type to use for the new unidirectional stream, must not be one of the standard types or a reserved type.
     * @return  HTTP stream that does not use HTTP/3 framing, has the stream type already sent and for which only the
     * outputstream is valid.
     * @throws IOException
     */
    HttpStream createUnidirectionalStream(long streamType) throws IOException;

    /**
     * HTTP/3 extension method: create a new bidirectional stream.
     * The returned stream does _not_ perform HTTP/3 framing; it's the callers responsibility to send the data in HTTP/3
     * frames or in a format that is compatible with HTTP/3 framing.
     */
    HttpStream createBidirectionalStream() throws IOException;

    /**
     * Sends a HTTP Datagram.
     * See https://www.rfc-editor.org/rfc/rfc9297
     * @param streamId the ID of the client-initiated bidirectional stream that the datagram is associated with.
     * @param data the data to send in the datagram
     */
    void sendDatagram(long streamId, byte[] data);

    /**
     * HTTP/3 extension method for adding additional settings.
     * https://www.rfc-editor.org/rfc/rfc9114.html#name-extensions-to-http-3
     * "Extensions are permitted to use new frame types (Section 7.2), new settings (Section 7.2.4.1), ..."
     * Note that this method must be called before the connection is established.
     */
    void addSettingsParameter(long identifier, long value);

    /**
     * HTTP/3 extension method for retrieving settings sent by the peer.
     * This method will block until the peer's SETTINGS frame has been received.
     * https://www.rfc-editor.org/rfc/rfc9114.html#name-extensions-to-http-3
     * "Extensions are permitted to use new frame types (Section 7.2), new settings (Section 7.2.4.1), ..."
     * Note that this method must be called after the peer's SETTINGS frame has been received.
     */
    Optional<Long> getPeerSettingsParameter(long identifier);

    /**
     * Returns whether streams on this connection can be reset with a partial delivery guarantee, see
     * {@link HttpStream#resetStreamAt(long, long)}. This requires the peer to support the "Stream Resets with Partial
     * Delivery" extension (https://www.ietf.org/archive/id/draft-ietf-quic-reliable-stream-reset-08.html), which is
     * known once the connection is established.
     *
     * @return  true when the peer has advertised support for receiving RESET_STREAM_AT frames
     */
    default boolean canUseReliableStreamReset() {
        return false;
    }
}
