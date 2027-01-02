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
package tech.kwik.flupke.httpbin;

import org.json.JSONObject;
import org.json.JSONTokener;
import tech.kwik.flupke.server.HttpRequestHandler;
import tech.kwik.flupke.server.HttpServerRequest;
import tech.kwik.flupke.server.HttpServerResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.http.HttpHeaders;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


public class HttpBinRequestHandler implements HttpRequestHandler {

    private static final int MAX_DELAY_IN_SEC = 60;

    private final Map<RequestKey, BiConsumer<HttpServerRequest, HttpServerResponse>> handlers = new LinkedHashMap<>();

    public HttpBinRequestHandler() {
        handlers.put(new RequestKey("GET", "/", "index"), this::indexRequest);
        handlers.put(new RequestKey("GET", "/hello", "hello"), this::helloRequest);
        handlers.put(new RequestKey("GET", "/hi", "hello"), this::helloRequest);
        handlers.put(new RequestKey("GET", "/headers", "headers as json "), this::getHeadersRequest);
        handlers.put(new RequestKey("POST", "/response-headers", "headers specified by json body"), this::postHeadersRequest);
        handlers.put(new RequestKey("POST", "/md5", "md5 hash of request body"), this::postForMd5);
        handlers.put(new RequestKey("GET", "/bytes", "/bytes/{n}: return n bytes"), this::getBytes);
        handlers.put(new RequestKey("GET", "/delay", "/delay/{n}: delay response for n seconds"), this::delayedRequest);
        handlers.put(new RequestKey("GET", "/slowbody", "/slowbody: a 30K response that is sent in 30 seconds"), this::slowBody);
    }

    @Override
    public void handleRequest(HttpServerRequest request, HttpServerResponse response) {
        String path = base(request.path());
        BiConsumer<HttpServerRequest, HttpServerResponse> handler =
                handlers.get(new RequestKey(request.method(), path, null));
        if (handler != null) {
            handler.accept(request, response);
        }
        else {
            response.setStatus(404);
        }
    }

    private String base(String path) {
        String base;
        if (path.startsWith("/")) {
            base = path.substring(1);
        }
        else {
            base = path;
        }
        int slashIndex = base.indexOf('/');
        if (slashIndex != -1) {
            base = base.substring(0, slashIndex);
        }
        return "/" + base;
    }

    private void indexRequest(HttpServerRequest httpServerRequest, HttpServerResponse httpServerResponse) {
        httpServerResponse.setStatus(200);
        try {
            String title = "httpbin powered by Flupke";
            String message = "Welcome to httpbin powered by Flupke!";
            OutputStreamWriter writer = new OutputStreamWriter(httpServerResponse.getOutputStream());
            writer.write("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"UTF-8\"><title>" + title + "</title>" +
                    "<style>body { font-family: Arial, sans-serif; background: #f7f7f7; margin: 40px; } h1 { color: #333; }" +
                    "table { border-collapse: collapse; width: 600px; background: #fff; box-shadow: 0 2px 8px rgba(0,0,0,0.05); }" +
                    "th, td { padding: 12px 18px; border-bottom: 1px solid #eee; text-align: left; } " +
                    "th { background: #f0f0f0; color: #555; } tr:last-child td { border-bottom: none; }" +
                    "</style></head><body><h1>" + message + "</h1><table><tr><th>Method</th><th>Path</th><th>Result</th></tr>\n");
            handlers.forEach((key, value) -> {
                try {
                    writer.write("<tr><td>" + key.method + "</td><td>" + key.path  + "</td><td>" + key.description + "</td></tr>\n");
                }
                catch (IOException e) {
                    // Ignore
                }
            });
            writer.write("</table></body></html>");
            writer.flush();
        }
        catch (IOException e) {
            // Nothing we can do here, status is already set, can't be changed anymore
        }
    }

    private void helloRequest(HttpServerRequest httpServerRequest, HttpServerResponse httpServerResponse) {
        try {
            httpServerResponse.setStatus(200);
            OutputStreamWriter writer = new OutputStreamWriter(httpServerResponse.getOutputStream());
            writer.write("Hello");
            writer.close();
        }
        catch (IOException e) {
            // Nothing we can do here, status is already set, can't be changed anymore
        }
    }

    private void getHeadersRequest(HttpServerRequest request, HttpServerResponse response) {
        response.setStatus(200);

        JSONObject jsonOuput = new JSONObject()
                .put("headers", new JSONObject(request.headers().map()));

        OutputStreamWriter writer = new OutputStreamWriter(response.getOutputStream());
        jsonOuput.write(writer, 2, 0);
        try {
            writer.flush();
        }
        catch (IOException e) {
            // Nothing we can do here, status is already set, can't be changed anymore
        }
    }

    private void postHeadersRequest(HttpServerRequest request, HttpServerResponse response) {
        response.setStatus(200);
        HttpHeaders headers = HttpHeaders.of(
            Map.of("Content-Type", List.of("application/json")),
            (s, s2) -> true
        );

        JSONObject headersJson = new JSONObject(new JSONTokener(request.body()));
        if (headersJson.has("headers")) {
            Map<String, List<String>> headersMap = new HashMap<>();
            headersJson.getJSONObject("headers").toMap().forEach((key, value) -> {
                if (value instanceof List) {
                    headersMap.put(key, (List<String>) value);
                }
                else {
                    headersMap.put(key, List.of(value.toString()));
                }
            });
            response.setHeaders(HttpHeaders.of(headersMap, (s, s2) -> true));
        }
    }

    private void postForMd5(HttpServerRequest httpServerRequest, HttpServerResponse httpServerResponse) {
        httpServerResponse.setStatus(200);
        // TODO: httpServerResponse.setHeader("Content-Type", "application/json");

        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] buffer = new byte[4096];
            int bytesRead;
            while ((bytesRead = httpServerRequest.body().read(buffer)) != -1) {
                md5.update(buffer, 0, bytesRead);
            }
            byte[] md5Hash = md5.digest();

            StringBuilder sb = new StringBuilder();
            for (byte b : md5Hash) {
                sb.append(String.format("%02x", b));
            }
            String md5HashString = sb.toString();
            JSONObject jsonOutput = new JSONObject().put("md5", md5HashString);

            OutputStreamWriter writer = new OutputStreamWriter(httpServerResponse.getOutputStream());
            jsonOutput.write(writer, 2, 0);
            writer.flush();
        }
        catch (Exception e) {
            httpServerResponse.setStatus(500);
        }
    }

    private void getBytes(HttpServerRequest httpServerRequest, HttpServerResponse httpServerResponse) {
        String path = httpServerRequest.path();
        Matcher m = Pattern.compile("/bytes/(\\d.+)").matcher(path);
        if (m.matches()) {
            String num = m.group(1);
            int numBytes = Integer.parseInt(num);
            try {
                httpServerResponse.setStatus(200);
                int bufferSize = 8192;
                for (int bytesSent = 0; bytesSent < numBytes; ) {
                    int bytesToSend = Math.min(bufferSize, numBytes - bytesSent);
                    byte[] buffer = new byte[bytesToSend];
                    for (int i = 0; i < bytesToSend; i++) {
                        buffer[i] = (byte) ((bytesSent + i) % 256);
                    }
                    httpServerResponse.getOutputStream().write(buffer);
                    bytesSent += bytesToSend;
                }
                httpServerResponse.getOutputStream().flush();
            }
            catch (Exception e) {
                httpServerResponse.setStatus(500);
            }
        }
        else {
            httpServerResponse.setStatus(400);
        }
    }

    private void delayedRequest(HttpServerRequest httpServerRequest, HttpServerResponse httpServerResponse) {
        String path = httpServerRequest.path();
        Matcher m = Pattern.compile("/delay/(\\d+)").matcher(path);
        int secondsDelay = 10;
        if (m.matches()) {
            String number = m.group(1);
            secondsDelay = Integer.min(Integer.parseInt(number), MAX_DELAY_IN_SEC);
        }
        try {
            Thread.sleep(secondsDelay * 1000);
            httpServerResponse.setStatus(200);
            OutputStreamWriter writer = new OutputStreamWriter(httpServerResponse.getOutputStream());
            writer.write("OK\nThis response was delayed by " + secondsDelay + " seconds.");
            writer.flush();
        }
        catch (InterruptedException e) {
        }
        catch (IOException e) {
            httpServerResponse.setStatus(500);
        }
    }

    private void slowBody(HttpServerRequest httpServerRequest, HttpServerResponse httpServerResponse) {
        int responseTime = 30;
        int responseSize = 30 * 1024;
        int blockSize = 100;
        String fileName = "maxhavelaar.txt";

        OutputStream writer = null;
        InputStream content = null;
        try {
            content = getClass().getResourceAsStream(fileName);
            if (content == null) {
                httpServerResponse.setStatus(500);
                return;
            }
            httpServerResponse.setStatus(200);
            writer = httpServerResponse.getOutputStream();

            int bytesSent = 0;
            byte[] buffer = new byte[blockSize];
            int interval = responseTime * 1000 / (responseSize / blockSize);
            while (bytesSent < responseSize) {
                int read = content.read(buffer);
                if (read == -1) {
                    content = getClass().getResourceAsStream(fileName);
                    read = content.read(buffer);
                }
                writer.write(buffer, 0, read);
                writer.flush();
                bytesSent += read;
                Thread.sleep(interval);
            }
        }
        catch (IOException | InterruptedException e) {
            try {
                if (writer != null) {
                    writer.close();
                }
            }
            catch (IOException ex) {}
        }
        finally {
            if (content != null) {
                try {
                    content.close();
                }
                catch (IOException e) {}
            }
        }
    }

    static private class RequestKey {
        String method;
        String path;
        String description;

        RequestKey(String method, String path, String description) {
            this.method = method;
            this.path = path;
            this.description = description;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            RequestKey that = (RequestKey) o;
            return method.equals(that.method) && path.equals(that.path);
        }

        @Override
        public int hashCode() {
            return 31 * method.hashCode() + path.hashCode();
        }
    }
}
