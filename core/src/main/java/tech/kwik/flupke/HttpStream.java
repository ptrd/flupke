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

import java.io.InputStream;
import java.io.OutputStream;

/**
 * A generic stream that runs over HTTP.
 */
public interface HttpStream {

    OutputStream getOutputStream();

    InputStream getInputStream();

    long getStreamId();

    default boolean isUnidirectional() {
        return !isBidirectional();
    }

    boolean isBidirectional();

    void abortReading(long errorCode);

    void resetStream(long errorCode);

    /**
     * Resets the stream while guaranteeing delivery of the stream data up to the given reliable size, resulting in a
     * RESET_STREAM_AT frame. Requires the peer to support the "Stream Resets with Partial Delivery" extension, see
     * {@link Http3Connection#canUseReliableStreamReset()}.
     *
     * @param errorCode  the HTTP/3 error code
     * @param reliableSize  the amount of stream data (bytes from the start of the stream) that will be delivered to the
     *                      peer, despite the reset; must not exceed the number of bytes written to the stream
     * @throws IllegalStateException  when the peer does not support the "Stream Resets with Partial Delivery" extension
     * @throws IllegalArgumentException  when reliableSize is negative or exceeds the number of bytes written to the
     *                                   stream
     * @throws UnsupportedOperationException  when this stream does not support reliable resets
     */
    default void resetStreamAt(long errorCode, long reliableSize) {
        throw new UnsupportedOperationException();
    }
}
