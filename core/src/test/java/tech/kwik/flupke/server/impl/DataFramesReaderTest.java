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
package tech.kwik.flupke.server.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tech.kwik.flupke.impl.DataFramesReader;
import tech.kwik.flupke.impl.MaxDataSizeExceededException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static tech.kwik.flupke.impl.Http3ConnectionImpl.FRAME_TYPE_DATA;

class DataFramesReaderTest {

    @Test
    void testReadSingleByte() throws Exception {
        byte[] inputData = new byte[] { FRAME_TYPE_DATA, 0x01, 0x7f };
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(inputData), 100);

        assertThat(reader.read()).isEqualTo(0x7f);
        assertThat(reader.read()).isEqualTo(-1);
    }

    @Test
    void readDataFromMultipleDataFrames() throws Exception {
        byte[] inputData = new byte[] {
                FRAME_TYPE_DATA, 0x01, (byte) 0xca,
                FRAME_TYPE_DATA, 0x02, (byte) 0xfe, (byte) 0xba,
                FRAME_TYPE_DATA, 0x01, (byte) 0xbe
        };
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(inputData), 100);

        byte[] buffer = new byte[10];
        int offset = 0;
        int read;
        do {
            read = reader.read(buffer, offset, buffer.length - offset);
            if (read > 0) {
                offset += read;
            }
        }
        while (read >= 0);
        byte[] data = Arrays.copyOf(buffer, offset);

        assertThat(data).isEqualTo(new byte[] { (byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe });
    }

    @Test
    void readDataFromMultipleDataFramesWithSomeZeroDataFrames() throws Exception {
        byte[] inputData = new byte[] {
                FRAME_TYPE_DATA, 0x01, (byte) 0xca,
                FRAME_TYPE_DATA, 0x00,
                FRAME_TYPE_DATA, 0x02, (byte) 0xfe, (byte) 0xba,
                FRAME_TYPE_DATA, 0x00,
                FRAME_TYPE_DATA, 0x00,
                FRAME_TYPE_DATA, 0x00,
                FRAME_TYPE_DATA, 0x01, (byte) 0xbe
        };
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(inputData), 100);

        byte[] buffer = new byte[10];
        int offset = 0;
        int read;
        do {
            read = reader.read(buffer, offset, buffer.length - offset);
            if (read > 0) {
                offset += read;
            }
        }
        while (read >= 0);
        byte[] data = Arrays.copyOf(buffer, offset);

        assertThat(data).isEqualTo(new byte[] { (byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe });
    }


    @Test
    void readDataFromMultipleDataFramesOneByOne() throws Exception {
        byte[] inputData = new byte[] {
                FRAME_TYPE_DATA, 0x01, (byte) 0xca,
                FRAME_TYPE_DATA, 0x02, (byte) 0xfe, (byte) 0xba,
                FRAME_TYPE_DATA, 0x01, (byte) 0xbe
        };
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(inputData), 100);

        byte[] buffer = new byte[10];
        int offset = 0;
        int read;
        do {
            read = reader.read();
            if (read >= 0) {
                buffer[offset] = (byte) read;
                offset ++;
            }
        }
        while (read >= 0);
        byte[] data = Arrays.copyOf(buffer, offset);

        assertThat(data).isEqualTo(new byte[] { (byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe });
    }

    @Test
    void readPartOfDataFrame() throws Exception {
        byte[] inputData = new byte[] {
                FRAME_TYPE_DATA, 0x04, 0x01, 0x02, 0x03, 0x04
        };
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(inputData), Long.MAX_VALUE);

        byte[] buffer = new byte[2];
        int read = reader.read(buffer);
        assertThat(read).isEqualTo(2);
        assertThat(buffer).isEqualTo(new byte[] { 0x01, 0x02 });

        read = reader.read(buffer);
        assertThat(read).isEqualTo(2);
        assertThat(buffer).isEqualTo(new byte[] { 0x03, 0x04 });

        read = reader.read(buffer);
        assertThat(read).isEqualTo(-1);
    }

    @Test
    void readingOneByteMoreThanLimitShouldThrow() throws Exception {
        // Given
        byte[] inputData = new byte[] {
                FRAME_TYPE_DATA, 0x12, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f, 0x10, 0x11
        };
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(inputData), 12);

        // When
        reader.read(new byte[12]);
        assertThatThrownBy(() -> reader.read())
                // Then
                .isInstanceOf(IOException.class);
    }

    @Test
    void readingMoreThanLimitShouldThrow() throws Exception {
        // Given
        byte[] inputData = new byte[] {
                FRAME_TYPE_DATA, 0x12, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f, 0x10, 0x11
        };
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(inputData), 12);

        // When
        assertThatThrownBy(() -> reader.readAllBytes())
                // Then
                .isInstanceOf(IOException.class);
    }

    @Test
    void readingExactlyLimitShouldNotThrow() throws Exception {
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(dataFrameOfSize(100)), 100);

        assertThat(reader.readAllBytes().length).isEqualTo(100);
    }

    @Test
    void readingExactlyLimitOneByOneShouldNotThrow() throws Exception {
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(dataFrameOfSize(10)), 10);
        for (int i = 0; i < 10; i++) {
            assertThat(reader.read()).isEqualTo((int) 'a');
        }

        assertThat(reader.read()).isEqualTo(-1);
    }

    @Test
    void readingOneByteMoreThanLimitOneByOneShouldThrow() throws Exception {
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(dataFrameOfSize(11)), 10);
        for (int i = 0; i < 10; i++) {
            assertThat(reader.read()).isEqualTo((int) 'a');
        }

        assertThatThrownBy(() -> reader.read())
                .isInstanceOf(MaxDataSizeExceededException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = { 0, -1, Long.MIN_VALUE })
    void zeroOrNegativeLimitMeansNoLimit(long maxDataSize) throws Exception {
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(dataFrameOfSize(100_000)), maxDataSize);

        assertThat(reader.readAllBytes().length).isEqualTo(100_000);
    }

    @Test
    void limitOfLongMaxValueMeansNoLimit() throws Exception {
        DataFramesReader reader = new DataFramesReader(new ByteArrayInputStream(dataFrameOfSize(100_000)), Long.MAX_VALUE);

        assertThat(reader.readAllBytes().length).isEqualTo(100_000);
    }

    private byte[] dataFrameOfSize(int payloadLength) {
        ByteBuffer buffer = ByteBuffer.allocate(1 + 4 + payloadLength);
        buffer.put((byte) FRAME_TYPE_DATA);
        buffer.putInt(0x80000000 | payloadLength);  // payload length as 4-byte variable length integer
        while (buffer.hasRemaining()) {
            buffer.put((byte) 'a');
        }
        return buffer.array();
    }
}
