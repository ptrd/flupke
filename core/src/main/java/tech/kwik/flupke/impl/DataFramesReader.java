/*
 * Copyright © 2025, 2026, 2027 Peter Doornbosch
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

import tech.kwik.core.generic.VariableLengthInteger;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.io.UncheckedIOException;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;

import static tech.kwik.flupke.impl.Http3ConnectionImpl.FRAME_TYPE_DATA;
import static tech.kwik.flupke.impl.Http3ConnectionImpl.FRAME_TYPE_HEADERS;
import static tech.kwik.flupke.impl.Http3ConnectionImpl.H3_FRAME_ERROR;
import static tech.kwik.flupke.impl.Http3ConnectionImpl.H3_FRAME_UNEXPECTED;

public class DataFramesReader extends InputStream {

    private final PushbackInputStream dataFramesStream;
    private final long maxDataSize;
    private long remainingDataFrameContent;
    private ConnectionError dataFramesStreamException;
    private long totalDataRead;
    private boolean trailingHeadersFrameReceived;
    private BiConsumer<Long, PushbackInputStream> nonDataFrameHandler = this::handleNonDataFrame;
    private LongConsumer gotDataFrameCallback = this::checkDataFrameAllowed;

    public DataFramesReader(InputStream inputStream, long maxDataSize) {
        this.maxDataSize = maxDataSize > 0 ? maxDataSize : Long.MAX_VALUE;
        if (inputStream instanceof PushbackInputStream) {
            this.dataFramesStream = (PushbackInputStream) inputStream;
        }
        else {
            this.dataFramesStream = new PushbackInputStream(inputStream);
        }
    }

    public DataFramesReader(InputStream input, long maxData, BiConsumer<Long, PushbackInputStream> nonDataFrameHandler,
                            LongConsumer dataFrameCallback) {
        this(input, maxData);
        this.nonDataFrameHandler = nonDataFrameHandler;
        this.gotDataFrameCallback = dataFrameCallback;
    }

    private boolean checkForMoreData() {
        if (remainingDataFrameContent == 0) {
            try {
                long frameType;
                long frameLength = 0;
                do {
                    int read = dataFramesStream.read();
                    if (read == -1) {
                        // End of file, so no more data.
                        return false;
                    }
                    dataFramesStream.unread(read);

                    frameType = VariableLengthInteger.parseLong(dataFramesStream);
                    if (frameType != FRAME_TYPE_DATA) {
                        nonDataFrameHandler.accept(frameType, dataFramesStream);
                    }
                    else {
                        frameLength = VariableLengthInteger.parseLong(dataFramesStream);
                    }
                }
                while (frameType != FRAME_TYPE_DATA || frameLength == 0);
                assert frameType == FRAME_TYPE_DATA && frameLength > 0;
                gotDataFrameCallback.accept(frameLength);
                remainingDataFrameContent = frameLength;
            }
            catch (IOException | UncheckedIOException e) {
                // https://www.rfc-editor.org/rfc/rfc9114.html#section-7.1
                // "Each frame's payload MUST contain exactly the fields identified in its description. A frame payload
                //  that contains additional bytes after the identified fields or a frame payload that terminates before
                //  the end of the identified fields MUST be treated as a connection error of type H3_FRAME_ERROR. "
                dataFramesStreamException = new ConnectionError(H3_FRAME_ERROR);
                return false;
            }
            catch (UncheckedConnectionError e) {
                dataFramesStreamException = e.toChecked();
                return false;
            }
        }
        return remainingDataFrameContent > 0;
    }

    private void handleNonDataFrame(long frameType, PushbackInputStream dataFramesStream) {
        if (frameType == FRAME_TYPE_HEADERS && !trailingHeadersFrameReceived) {
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.1
            // "3. optionally, the trailer section, if present, sent as a single HEADERS frame."
            trailingHeadersFrameReceived = true;
        }
        else if (! Http3ConnectionImpl.unknownFrameType(frameType) || Http3ConnectionImpl.isReservedHttp2FrameType(frameType)) {
            invalidFrameSequence();
        }
        try {
            long frameLength = VariableLengthInteger.parseLong(dataFramesStream);
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-7.2.8
            // "These frames have no semantics, and they MAY be sent on any stream where frames are allowed to be sent. "
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-9
            // "Implementations MUST ignore unknown or unsupported values in all extensible protocol elements."
            // Must skip exactly, so that a truncated frame is detected (and treated as a connection error).
            Http3ConnectionImpl.skipExact(dataFramesStream, frameLength);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void checkDataFrameAllowed(long dataFrameLength) {
        if (trailingHeadersFrameReceived) {
            invalidFrameSequence();
        }
    }

    private void invalidFrameSequence() {
        // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.1
        // "Receipt of an invalid sequence of frames MUST be treated as a connection error of type H3_FRAME_UNEXPECTED.
        //  In particular, a DATA frame before any HEADERS frame, or a HEADERS or DATA frame after the trailing HEADERS
        //  frame, is considered invalid. Other frame types, especially unknown frame types, might be permitted subject
        //  to their own rules; see Section 9."
        throw new UncheckedConnectionError(new ConnectionError(H3_FRAME_UNEXPECTED));
    }

    public InputStream getDataFramesStream() {
        return this;
    }

    @Override
    public int read() throws IOException {
        if (!checkForMoreData()) {
            return -1;
        }
        checkMaxData();
        int data = dataFramesStream.read();
        if (data == -1) {
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-7.1
            // "A frame payload (...) that terminates before the end of the identified fields MUST be treated as a connection error of type H3_FRAME_ERROR. "
            dataFramesStreamException = new ConnectionError(H3_FRAME_ERROR);
            return -1;
        }
        remainingDataFrameContent--;
        totalDataRead++;
        return data;
    }

    private void checkMaxData() throws IOException {
        if (totalDataRead >= maxDataSize) {
            throw new MaxDataSizeExceededException();
        }
    }

    @Override
    public int read(byte[] b) throws IOException {
        return read(b, 0, b.length);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (!checkForMoreData()) {
            return -1;
        }
        checkMaxData();
        assert remainingDataFrameContent > 0;

        int read;
        int max = (maxDataSize - totalDataRead > Integer.MAX_VALUE) ? Integer.MAX_VALUE : (int) (maxDataSize - totalDataRead);
        if (remainingDataFrameContent < len) {
            read = dataFramesStream.read(b, off, Integer.min((int) remainingDataFrameContent, max));
        }
        else {
            read = dataFramesStream.read(b, off, Integer.min(len, max));
        }
        if (read == -1) {
            // https://www.rfc-editor.org/rfc/rfc9114.html#section-7.1
            // "A frame payload (...) that terminates before the end of the identified fields MUST be treated as a connection error of type H3_FRAME_ERROR. "
            dataFramesStreamException = new ConnectionError(H3_FRAME_ERROR);
            return -1;
        }
        remainingDataFrameContent -= read;
        totalDataRead += read;
        return read;
    }

    @Override
    public void close() throws IOException {
        dataFramesStream.close();
    }

    public void checkForConnectionError() throws ConnectionError {
        if (dataFramesStreamException != null) {
            throw dataFramesStreamException;
        }
    }
}
