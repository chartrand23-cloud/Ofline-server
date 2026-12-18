package com.oflineserver;

import android.util.Log;
import android.os.StatFs;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class WebUploadServer extends Thread {
    private static final String TAG = "OfflineTVUpload";
    private static final String PAGE =
            "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>" +
            "<title>Offline TV Server</title><h1>Send videos to the TV server</h1>" +
            "<p>Choose one or more video files. Keep this phone on the same Wi-Fi.</p>" +
            "<input id=f type=file accept='video/*' multiple><button id=b>Upload</button>" +
            "<p id=s></p><script>const s=document.querySelector('#s');" +
            "document.querySelector('#b').onclick=async()=>{const fs=[...document.querySelector('#f').files];" +
            "if(!fs.length){s.textContent='Choose a file first.';return}for(const f of fs){" +
            "s.textContent='Uploading '+f.name+'…';const r=await fetch('/upload?name='+encodeURIComponent(f.name)," +
            "{method:'POST',headers:{'Content-Type':'application/octet-stream'},body:f});" +
            "if(!r.ok){s.textContent='Upload failed: '+f.name;return}}s.textContent='Upload complete.'};</script>";

    private final File directory;
    private ServerSocket serverSocket;
    private volatile boolean closed;

    WebUploadServer(File directory, int port) throws IOException {
        super("offline-upload-listener");
        this.directory = directory;
        setDaemon(true);
        serverSocket = new ServerSocket(port);
    }

    @Override
    public void run() {
        while (!closed) {
            try {
                Socket socket = serverSocket.accept();
                socket.setSoTimeout(60_000);
                new Thread(() -> handle(socket), "offline-upload-client").start();
            } catch (IOException error) {
                if (!closed) {
                    Log.e(TAG, "Upload server stopped unexpectedly", error);
                }
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            HttpRequest request = HttpRequest.read(client.getInputStream());
            if (request == null) {
                return;
            }
            String path = request.target.split("\\?", 2)[0];
            if ("GET".equals(request.method) && ("/".equals(path) || "/index.html".equals(path))) {
                respond(client.getOutputStream(), 200, "text/html; charset=utf-8",
                        PAGE.getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(request.method) && "/upload".equals(path)) {
                receiveUpload(request, client.getOutputStream());
            } else {
                respond(client.getOutputStream(), 404, "text/plain; charset=utf-8",
                        "Not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception error) {
            Log.w(TAG, "Upload request failed", error);
        }
    }

    private synchronized void receiveUpload(HttpRequest request, OutputStream response)
            throws Exception {
        String name = queryValue(request.target, "name");
        if (name == null || name.trim().isEmpty()) {
            respond(response, 400, "text/plain; charset=utf-8",
                    "Missing file name".getBytes(StandardCharsets.UTF_8));
            return;
        }
        name = sanitize(name);
        long length = request.contentLength();
        if (length <= 0) {
            respond(response, 400, "text/plain; charset=utf-8",
                    "Empty upload".getBytes(StandardCharsets.UTF_8));
            return;
        }
        long available = new StatFs(directory.getPath()).getAvailableBytes();
        if (length > Math.max(0, available - 64L * 1024 * 1024)) {
            respond(response, 507, "text/plain; charset=utf-8",
                    "Not enough free storage".getBytes(StandardCharsets.UTF_8));
            return;
        }
        File destination = uniqueFile(name);
        File temporary = new File(directory, UUID.randomUUID().toString() + ".part");
        boolean complete = false;
        try (FileOutputStream file = new FileOutputStream(temporary)) {
            byte[] buffer = new byte[64 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int count = request.body.read(buffer, 0,
                        (int) Math.min(buffer.length, remaining));
                if (count < 0) {
                    throw new IOException("Upload ended before all bytes arrived");
                }
                file.write(buffer, 0, count);
                remaining -= count;
            }
            file.getFD().sync();
            complete = true;
        } finally {
            if (!complete) {
                temporary.delete();
            }
        }
        if (!temporary.renameTo(destination)) {
            temporary.delete();
            throw new IOException("Could not save uploaded file");
        }
        respond(response, 201, "text/plain; charset=utf-8",
                "Upload complete".getBytes(StandardCharsets.UTF_8));
    }

    private File uniqueFile(String name) {
        File candidate = new File(directory, name);
        if (!candidate.exists()) {
            return candidate;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        int index = 2;
        do {
            candidate = new File(directory, base + " (" + index++ + ")" + extension);
        } while (candidate.exists());
        return candidate;
    }

    private static String sanitize(String name) {
        String clean = name.replace('\\', '/');
        clean = clean.substring(clean.lastIndexOf('/') + 1);
        clean = clean.replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) {
            return "video";
        }
        return clean.length() > 120 ? clean.substring(clean.length() - 120) : clean;
    }

    private static String queryValue(String target, String key) throws Exception {
        int queryStart = target.indexOf('?');
        if (queryStart < 0) {
            return null;
        }
        String[] parts = target.substring(queryStart + 1).split("&");
        for (String part : parts) {
            int equals = part.indexOf('=');
            if (equals > 0 && key.equals(URLDecoder.decode(part.substring(0, equals), "UTF-8"))) {
                return URLDecoder.decode(part.substring(equals + 1), "UTF-8");
            }
        }
        return null;
    }

    private static void respond(OutputStream output, int status, String type, byte[] body)
            throws IOException {
        String reason = status == 200 ? "OK" : status == 201 ? "Created" :
                status == 400 ? "Bad Request" : status == 507 ? "Insufficient Storage" :
                "Not Found";
        output.write(("HTTP/1.1 " + status + " " + reason + "\r\n" +
                "Content-Type: " + type + "\r\n" +
                "Content-Length: " + body.length + "\r\n" +
                "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    void close() {
        closed = true;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
    }
}
