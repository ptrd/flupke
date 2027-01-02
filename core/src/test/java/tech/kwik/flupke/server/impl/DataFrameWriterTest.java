/*
 * Copyright © 2026, 2027 Peter Doornbosch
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class DataFrameWriterTest {

    @Test
    void writeSingleByteShouldProduceDataFrameWithOneBytePayload() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataFrameWriter writer = new DataFrameWriter(output);

        writer.write(0x42);

        assertThat(output.toByteArray()).containsExactly(0x00, 0x01, 0x42);
        assertThat(writer.getBytesWritten()).isEqualTo(1);
    }

    @Test
    void writeByteArrayShouldProduceDataFrameWithFullArrayAsPayload() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataFrameWriter writer = new DataFrameWriter(output);

        writer.write("hello".getBytes());

        assertThat(output.toByteArray()).containsExactly(0x00, 0x05, 'h', 'e', 'l', 'l', 'o');
        assertThat(writer.getBytesWritten()).isEqualTo(5);
    }

    @Test
    void writeWithOffsetAndLengthShouldOnlyWriteThatRange() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataFrameWriter writer = new DataFrameWriter(output);

        writer.write("0123456789".getBytes(), 3, 4);

        assertThat(output.toByteArray()).containsExactly(0x00, 0x04, '3', '4', '5', '6');
        assertThat(writer.getBytesWritten()).isEqualTo(4);
    }

    @Test
    void writeWithLengthSmallerThanOffsetShouldNotLoseData() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataFrameWriter writer = new DataFrameWriter(output);

        writer.write("0123456789".getBytes(), 8, 2);

        assertThat(output.toByteArray()).containsExactly(0x00, 0x02, '8', '9');
        assertThat(writer.getBytesWritten()).isEqualTo(2);
    }

    @Test
    void writeWithLongPayloadShouldUseTwoByteLength() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataFrameWriter writer = new DataFrameWriter(output);
        byte[] data = new byte[300];
        data[10] = 1;
        data[299] = 2;

        writer.write(data, 10, 290);

        byte[] result = output.toByteArray();
        assertThat(result).hasSize(1 + 2 + 290);
        assertThat(result).startsWith(0x00, 0x41, 0x22);  // 290 = 0x0122, 2-byte varint prefix 0x40
        assertThat(result[3]).isEqualTo((byte) 1);
        assertThat(result[result.length - 1]).isEqualTo((byte) 2);
    }
}
