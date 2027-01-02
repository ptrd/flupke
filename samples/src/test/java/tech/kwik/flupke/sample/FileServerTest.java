/*
 * Copyright © 2021, 2022, 2023, 2024, 2025, 2026, 2027 Peter Doornbosch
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
package tech.kwik.flupke.sample;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.kwik.flupke.server.HttpServerRequest;
import tech.kwik.flupke.server.HttpServerResponse;
import tech.kwik.flupke.server.impl.HttpServerRequestImpl;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

public class FileServerTest {

    private FileServer fileServer;
    private File wwwDir;

    @BeforeEach
    public void initFileServer() throws IOException {
        wwwDir = Files.createTempDirectory("www").toFile();
        fileServer = new FileServer(wwwDir);
    }

    @Test
    public void handleSimpleFileRequest() throws IOException {
        // Given
        Files.write(new File(wwwDir, "file").toPath(), "Hello World!".getBytes());
        HttpServerResponse response = mock(HttpServerResponse.class);
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        when(response.getOutputStream()).thenReturn(byteArrayOutputStream);

        // When
        fileServer.handleRequest(createGetRequest("file"), response);

        // Then
        assertThat(byteArrayOutputStream.toString()).isEqualTo("Hello World!");
    }

    @Test
    public void testFileNotFoundRequest() throws IOException {
        // Given
        HttpServerResponse response = mock(HttpServerResponse.class);
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        when(response.getOutputStream()).thenReturn(byteArrayOutputStream);

        // When
        fileServer.handleRequest(createGetRequest("doesnotexist"), response);

        // Then
        assertThat(byteArrayOutputStream.size()).isEqualTo(0);
        verify(response).setStatus(intThat(arg -> arg == 404));
    }

    @Test
    public void pathTraversalViaStartsWithBypassAllowsAccessToSiblingDirectory() throws IOException {
        // Given: a parent containing wwwDir and a sibling directory sharing its name prefix
        File parent = Files.createTempDirectory("traversal-test-root").toFile();
        File localWwwDir = new File(parent, "www");
        localWwwDir.mkdir();
        File siblingDir = new File(parent, "www-outside");
        siblingDir.mkdir();
        File secretFile = new File(siblingDir, "secret.txt");
        Files.write(secretFile.toPath(), "secret content!".getBytes());

        FileServer server = new FileServer(localWwwDir);
        HttpServerResponse response = mock(HttpServerResponse.class);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        when(response.getOutputStream()).thenReturn(out);

        // When: request traverses sideways into the sibling directory
        server.handleRequest(createGetRequest("../www-outside/secret.txt"), response);

        // Then: access outside wwwDir must be denied
        assertThat(out.toString()).isEmpty();
        verify(response).setStatus(404);
    }

    private HttpServerRequest createGetRequest(String filename) throws IOException {
        return new HttpServerRequestImpl("GET", filename, null, null, new InetSocketAddress(Inet4Address.getByAddress(new byte[] { 10, 0, 0, 58 }), 443), mock(InputStream.class));
    }
}