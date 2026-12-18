package com.oflineserver;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

final class HttpRequest {
    final String method;
    final String target;
    final Map<String, String> headers;
    final InputStream body;

    private HttpRequest(String method, String target, Map<String, String> headers,
                        InputStream body) {
        this.method = method;
        this.target = target;
        this.headers = headers;
        this.body = body;
    }

    static HttpRequest read(InputStream source) throws IOException {
        BufferedInputStream input = source instanceof BufferedInputStream
                ? (BufferedInputStream) source : new BufferedInputStream(source);
        String requestLine = readLine(input, 8192);
        if (requestLine == null || requestLine.isEmpty()) {
            return null;
        }
        String[] parts = requestLine.split(" ", 3);
        if (parts.length < 2) {
            throw new IOException("Malformed request line");
        }

        Map<String, String> headers = new HashMap<>();
        int total = requestLine.length();
        while (true) {
            String line = readLine(input, 8192);
            if (line == null || line.isEmpty()) {
                break;
            }
            total += line.length();
            if (total > 65536) {
                throw new IOException("Request headers too large");
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                        line.substring(colon + 1).trim());
            }
        }
        return new HttpRequest(parts[0].toUpperCase(Locale.US), parts[1], headers, input);
    }

    private static String readLine(InputStream input, int limit) throws IOException {
        StringBuilder line = new StringBuilder();
        int previous = -1;
        while (line.length() < limit) {
            int next = input.read();
            if (next == -1) {
                return line.length() == 0 ? null : line.toString();
            }
            if (previous == '\r' && next == '\n') {
                line.setLength(line.length() - 1);
                return line.toString();
            }
            line.append((char) next);
            previous = next;
        }
        throw new IOException("HTTP line too long");
    }

    long contentLength() throws IOException {
        String value = headers.get("content-length");
        if (value == null) {
            return 0;
        }
        try {
            long length = Long.parseLong(value);
            if (length < 0) {
                throw new NumberFormatException();
            }
            return length;
        } catch (NumberFormatException error) {
            throw new IOException("Invalid content length");
        }
    }
}
