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

import tech.kwik.core.generic.VariableLengthInteger;
import tech.kwik.qpack.Decoder;
import tech.kwik.qpack.Encoder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.stream.Collectors;


// https://www.rfc-editor.org/rfc/rfc9114.html#section-7.2.2
public class HeadersFrame extends Http3Frame {

    // https://www.rfc-editor.org/rfc/rfc9114.html#name-request-pseudo-header-field
    public static final String PSEUDO_HEADER_METHOD = ":method";
    public static final String PSEUDO_HEADER_SCHEME = ":scheme";
    public static final String PSEUDO_HEADER_AUTHORITY = ":authority";
    public static final String PSEUDO_HEADER_PATH = ":path";
    // https://www.rfc-editor.org/rfc/rfc9114.html#name-response-pseudo-header-fiel
    public static final String PSEUDO_HEADER_STATUS = ":status";
    // https://www.rfc-editor.org/rfc/rfc9220.html#name-websockets-upgrade-over-htt
    public static final String PSEUDO_HEADER_PROTOCOL = ":protocol";

    protected HttpHeaders httpHeaders;
    protected Map<String, String> pseudoHeaders;

    public HeadersFrame() {
        pseudoHeaders = new HashMap<>();
        httpHeaders = HttpHeaders.of(Collections.emptyMap(), (a,b) -> true);
    }

    public HeadersFrame(String pseudoHeader, String value) {
        pseudoHeaders = new HashMap<>();
        pseudoHeaders.put(pseudoHeader, value);
        httpHeaders = HttpHeaders.of(Collections.emptyMap(), (a,b) -> true);
    }

    public HeadersFrame(String... keyOrValues) {
        pseudoHeaders = new HashMap<>();
        if (keyOrValues.length % 2 != 0) {
            throw new IllegalArgumentException("Even number of arguments expected");
        }
        for (int i = 0; i < keyOrValues.length; i += 2) {
            String key = keyOrValues[i];
            String value = keyOrValues[i+1];
            if (key.startsWith(":")) {
                pseudoHeaders.put(key, value);
            }
        }
        httpHeaders = HttpHeaders.of(Collections.emptyMap(), (a,b) -> true);
    }

    public HeadersFrame(HttpHeaders headers, Map<String, String> pseudoHeaders) {
        if (pseudoHeaders.keySet().stream().anyMatch(key -> ! key.startsWith(":"))) {
            throw new IllegalArgumentException("Pseudo headers must start with ':'");
        }
        this.pseudoHeaders = Objects.requireNonNull(pseudoHeaders);
        if (headers != null) {
            this.httpHeaders = headers;
        }
        else {
            httpHeaders = HttpHeaders.of(Collections.emptyMap(), (a,b) -> true);
        }
    }

    public byte[] toBytes(Encoder encoder) {
        List<Map.Entry<String, String>> qpackHeaders = new ArrayList<>();
        addPseudoHeaders(qpackHeaders);
        addHeaders(qpackHeaders);

        ByteBuffer compressedHeaders = encoder.compressHeaders(qpackHeaders);
        compressedHeaders.flip();

        ByteBuffer payloadLength = ByteBuffer.allocate(4);
        VariableLengthInteger.encode(compressedHeaders.limit(), payloadLength);
        payloadLength.flip();

        byte[] data = new byte[1 + payloadLength.limit() + compressedHeaders.limit()];
        data[0] = 0x01;  // Header frame
        payloadLength.get(data, 1, payloadLength.limit());
        compressedHeaders.get(data, 1 + payloadLength.limit(), compressedHeaders.limit());

        return data;
    }

    /**
     * Parses the header block, rejecting it when the decoded field section is larger than the given maximum.
     * As QPACK can expand a small header block into a much larger field section, limiting the size of the
     * (compressed) frame alone is not sufficient.
     * @param maxFieldSectionSize  maximum size of the decoded field section, as defined by RFC 9114 section 4.2.2
     * @throws MaxHeaderSizeExceededException  when the decoded field section is larger than the given maximum
     */
    public HeadersFrame parsePayload(byte[] headerBlock, Decoder decoder, long maxFieldSectionSize) throws IOException {
        List<Map.Entry<String, String>> headersList = decoder.decodeStream(new ByteArrayInputStream(headerBlock));
        if (fieldSectionSize(headersList) > maxFieldSectionSize) {
            throw new MaxHeaderSizeExceededException();
        }
        // Append to a mutable list per name; merging immutable lists would be quadratic in the number of duplicate fields.
        Map<String, List<String>> headersMap = new HashMap<>();
        for (Map.Entry<String, String> entry : headersList) {
            headersMap.computeIfAbsent(entry.getKey(), key -> new ArrayList<>()).add(entry.getValue());
        }
        // https://www.rfc-editor.org/rfc/rfc9114#name-http-control-data
        // "Pseudo-header fields are not HTTP fields."
        extractPseudoHeaders(headersMap);
        httpHeaders = HttpHeaders.of(headersMap, (key, value) -> ! key.startsWith(":"));
        return this;
    }

    private static long fieldSectionSize(List<Map.Entry<String, String>> fields) {
        // https://www.rfc-editor.org/rfc/rfc9114.html#section-4.2.2
        // "The size of a field list is calculated based on the uncompressed size of fields, including the length of
        //  the name and value in bytes plus an overhead of 32 bytes for each field."
        long size = 0;
        for (Map.Entry<String, String> field : fields) {
            size += field.getKey().length() + field.getValue().length() + 32;
        }
        return size;
    }

    private void extractPseudoHeaders(Map<String, List<String>> headersMap) {
        headersMap.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(":"))
                .forEach(entry -> pseudoHeaders.put(entry.getKey(), entry.getValue().get(0)));
    }

    private void addPseudoHeaders(List<Map.Entry<String, String>> qpackHeaders) {
        pseudoHeaders.entrySet().forEach(entry -> qpackHeaders.add(entry));
    }

    private void addHeaders(List<Map.Entry<String, String>> qpackHeaders) {
        httpHeaders.map().entrySet().forEach(entry -> {
            String value = entry.getValue().stream().collect(Collectors.joining(","));
            // https://tools.ietf.org/html/draft-ietf-quic-http-28#4.1.1
            // "As in HTTP/2, characters in field names MUST be converted to lowercase prior to their encoding."
            qpackHeaders.add(new AbstractMap.SimpleEntry<>(entry.getKey().toLowerCase(), value));
        });
    }

    public String getPseudoHeader(String header) {
        return pseudoHeaders.get(header);
    }

    public HttpHeaders headers() {
        return httpHeaders;
    }

    /**
     * Returns the size of the uncompressed headers.
     * @return
     */
    public long getHeadersSize() {
        return pseudoHeaders.entrySet().stream()
                .mapToLong(entry -> entry.getKey().length() + entry.getValue().length())
                .sum() +
                httpHeaders.map().entrySet().stream()
                        .mapToLong(entry -> entry.getKey().length() + entry.getValue().stream().mapToLong(String::length).sum())
                        .sum();
    }
}
