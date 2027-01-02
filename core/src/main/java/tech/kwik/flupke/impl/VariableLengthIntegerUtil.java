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
package tech.kwik.flupke.impl;

import tech.kwik.core.generic.VariableLengthInteger;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;

/**
 * Util methods for Variable Length Integer; should ultimately be moved to Kwik library.
 */
public class VariableLengthIntegerUtil {

    public static void write(long value, OutputStream outputStream) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(8);
        int numberOfBytes = VariableLengthInteger.encode(value, buffer);
        buffer.flip();
        for (int i = 0; i < numberOfBytes; i++) {
            outputStream.write(buffer.get());
        }
    }

    /**
     * Reads a variable length integer from the input stream, and pushes it back to the stream so it can be reread.
     * @param inputStream  pushback buffer must be at least 8 bytes!
     * @return
     * @throws IOException
     */
    public static long peekLong(PushbackInputStream inputStream) throws IOException {
        int firstByte = inputStream.read();
        if (firstByte == -1) {
            throw new EOFException();
        }
        // Push back the bytes as read (instead of re-encoding the value), as the value may not be minimally encoded.
        int numberOfBytes = 1 << ((firstByte & 0xc0) >> 6);
        byte[] bytes = new byte[numberOfBytes];
        bytes[0] = (byte) firstByte;
        int read = inputStream.readNBytes(bytes, 1, numberOfBytes - 1);
        if (read < numberOfBytes - 1) {
            inputStream.unread(bytes, 0, 1 + read);
            throw new EOFException();
        }
        inputStream.unread(bytes);

        return VariableLengthInteger.parseLong(new ByteArrayInputStream(bytes));
    }
}
