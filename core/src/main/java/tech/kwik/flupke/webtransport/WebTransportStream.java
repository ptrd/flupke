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
package tech.kwik.flupke.webtransport;

import java.io.InputStream;
import java.io.OutputStream;

// https://www.ietf.org/archive/id/draft-ietf-webtrans-overview-06.html#name-streams
public interface WebTransportStream {

    /**
     * Returns an output stream for sending data on this WebTransport stream. A "FIN" is sent when the stream is closed.
     * https://www.ietf.org/archive/id/draft-ietf-webtrans-overview-06.html#name-streams
     * "Any WebTransport protocol SHALL provide the following operations on an individual stream:
     *  - send bytes
     *  Add bytes into the stream send buffer. The sender can also indicate a FIN, signalling the fact that no new data
     *  will be send on the stream. Not applicable for incoming unidirectional streams."
     * @return
     */
    OutputStream getOutputStream();

    /**
     * Returns an input stream for receiving data on this WebTransport stream. When a "FIN" is received, the input stream
     * will be closed.
     * https://www.ietf.org/archive/id/draft-ietf-webtrans-overview-06.html#name-streams
     * "Any WebTransport protocol SHALL provide the following operations on an individual stream:
     *  - receive bytes
     *  Removes bytes from the stream receive buffer. FIN can be received together with the stream data. Not applicable
     *  for outgoing unidirectional streams."
     *
     * @return
     */
    InputStream getInputStream();

    /**
     * Returns true if this is a unidirectional stream, false if this is a bidirectional stream.
     * @return
     */
    boolean isUnidirectional();

    /**
     * Returns true if this is a bidirectional stream, false if this is a unidirectional stream.
     * @return
     */
    boolean isBidirectional();

    /**
     * Returns the stream ID of this WebTransport stream.
     * @return
     */
    long getStreamId();

    /**
     * Aborts the send side of this stream; equivalent to {@link #resetStream(long, long)} with an application reliable
     * size of 0.
     * https://www.ietf.org/archive/id/draft-ietf-webtrans-overview-14.html#section-4.3
     * "abort send side - Sends a signal to the peer that the write side of the stream has been aborted, including an
     *  offset in the stream that is reliably delivered. (...) If omitted, the offset is 0."
     *
     * @param applicationErrorCode  the application error code, an unsigned 32-bit integer
     * @throws IllegalArgumentException  when the application error code is not an unsigned 32-bit integer
     * @throws UnsupportedOperationException  when this implementation does not support resetting streams
     */
    default void resetStream(long applicationErrorCode) {
        throw new UnsupportedOperationException();
    }

    /**
     * Aborts the send side of this stream, while guaranteeing delivery of the given number of bytes the application
     * wrote to the stream.
     * https://www.ietf.org/archive/id/draft-ietf-webtrans-overview-14.html#section-4.3
     * "abort send side - Sends a signal to the peer that the write side of the stream has been aborted, including an
     *  offset in the stream that is reliably delivered. Discards the send buffer after that offset; if possible, no
     *  currently outstanding data after the provided send offset is transmitted or retransmitted. If omitted, the
     *  offset is 0. An unsigned 32-bit error code can be supplied as a part of the signal to the peer; if omitted, the
     *  error code is 0."
     * The application error code is mapped into the range of HTTP/3 error codes reserved for WT_APPLICATION_ERROR. When
     * the peer supports reliable stream resets, the stream is reset with a RESET_STREAM_AT frame whose reliable size is
     * the size of the WebTransport stream header plus the given application reliable size. Otherwise, or when that sum
     * is 0, the stream is reset with a RESET_STREAM frame, which does not guarantee delivery of data at all.
     * For an incoming unidirectional stream, which has no send side, this method checks its arguments and does nothing
     * else.
     *
     * @param applicationErrorCode  the application error code, an unsigned 32-bit integer
     * @param applicationReliableSize  the number of bytes, counted from the first byte the application wrote to the
     *                                 stream, that are delivered to the peer despite the reset
     * @throws IllegalArgumentException  when the application error code is not an unsigned 32-bit integer, when the
     *                                   application reliable size is negative or too large to add to the size of the
     *                                   stream header, or, for a RESET_STREAM_AT frame, when the reliable size exceeds
     *                                   the number of bytes written to the stream
     * @throws UnsupportedOperationException  when this implementation does not support resetting streams
     */
    default void resetStream(long applicationErrorCode, long applicationReliableSize) {
        throw new UnsupportedOperationException();
    }

    /**
     * Aborts the receive side of this stream, possibly resulting in a STOP_SENDING frame.
     * https://www.ietf.org/archive/id/draft-ietf-webtrans-overview-14.html#section-4.3
     * "abort receive side - Sends a signal to the peer that the read side of the stream has been aborted. Discards the
     *  receive buffer; the peer SHOULD abort the corresponding send side in response (similar to Section 3.5 of
     *  [RFC9000]). An unsigned 32-bit error code can be supplied as a part of the signal to the peer."
     * The application error code is mapped into the range of HTTP/3 error codes reserved for WT_APPLICATION_ERROR.
     *
     * @param applicationErrorCode  the application error code, an unsigned 32-bit integer
     * @throws IllegalArgumentException  when the application error code is not an unsigned 32-bit integer
     * @throws UnsupportedOperationException  when this implementation does not support aborting reading
     */
    default void abortReading(long applicationErrorCode) {
        throw new UnsupportedOperationException();
    }
}
