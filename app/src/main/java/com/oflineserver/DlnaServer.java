package com.oflineserver;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class DlnaServer {
    private static final String TAG = "OfflineTVDLNA";
    private static final String SSDP_ADDRESS = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String DEVICE_TYPE =
            "urn:schemas-upnp-org:device:MediaServer:1";
    private static final String CONTENT_DIRECTORY =
            "urn:schemas-upnp-org:service:ContentDirectory:1";
    private static final String CONNECTION_MANAGER =
            "urn:schemas-upnp-org:service:ConnectionManager:1";

    private final Context context;
    private final File directory;
    private final int port;
    private final String uuid;
    private final ServerSocket serverSocket;
    private volatile boolean closed;
    private Thread httpThread;
    private Thread ssdpThread;

    DlnaServer(Context context, File directory, int port) throws IOException {
        this.context = context.getApplicationContext();
        this.directory = directory;
        this.port = port;
        String saved = context.getSharedPreferences(MediaServerService.PREFERENCES,
                Context.MODE_PRIVATE).getString("device_uuid", null);
        if (saved == null) {
            saved = UUID.randomUUID().toString();
            context.getSharedPreferences(MediaServerService.PREFERENCES,
                    Context.MODE_PRIVATE).edit().putString("device_uuid", saved).apply();
        }
        uuid = saved;
        serverSocket = new ServerSocket(port);
    }

    void start() {
        httpThread = new Thread(this::serveHttp, "offline-dlna-http");
        httpThread.setDaemon(true);
        httpThread.start();
        ssdpThread = new Thread(this::serveSsdp, "offline-dlna-ssdp");
        ssdpThread.setDaemon(true);
        ssdpThread.start();
    }

    void close() {
        closed = true;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
    }

    private void serveHttp() {
        while (!closed) {
            try {
                Socket socket = serverSocket.accept();
                socket.setSoTimeout(60_000);
                new Thread(() -> handleHttp(socket), "offline-dlna-client").start();
            } catch (IOException error) {
                if (!closed) {
                    Log.e(TAG, "DLNA HTTP server stopped unexpectedly", error);
                }
            }
        }
    }

    private void handleHttp(Socket socket) {
        try (Socket client = socket) {
            HttpRequest request = HttpRequest.read(client.getInputStream());
            if (request == null) {
                return;
            }
            String path = request.target.split("\\?", 2)[0];
            if ("GET".equals(request.method) && "/description.xml".equals(path)) {
                sendText(client.getOutputStream(), 200, "text/xml; charset=utf-8",
                        descriptionXml());
            } else if ("GET".equals(request.method) &&
                    "/contentdirectory.xml".equals(path)) {
                sendText(client.getOutputStream(), 200, "text/xml; charset=utf-8",
                        contentDirectoryXml());
            } else if ("GET".equals(request.method) &&
                    "/connectionmanager.xml".equals(path)) {
                sendText(client.getOutputStream(), 200, "text/xml; charset=utf-8",
                        connectionManagerXml());
            } else if ("POST".equals(request.method) &&
                    "/control/contentdirectory".equals(path)) {
                handleBrowse(request, client.getOutputStream());
            } else if ("POST".equals(request.method) &&
                    "/control/connectionmanager".equals(path)) {
                handleConnectionManager(request, client.getOutputStream());
            } else if (("GET".equals(request.method) || "HEAD".equals(request.method)) &&
                    path.startsWith("/media/")) {
                sendMedia(request, path.substring("/media/".length()),
                        client.getOutputStream(), "HEAD".equals(request.method));
            } else {
                sendText(client.getOutputStream(), 404, "text/plain; charset=utf-8",
                        "Not found");
            }
        } catch (Exception error) {
            Log.w(TAG, "DLNA request failed", error);
        }
    }

    private void handleBrowse(HttpRequest request, OutputStream output) throws IOException {
        String body = readBody(request);
        String action = request.headers.get("soapaction");
        if (action == null || !action.toLowerCase(Locale.US).contains("#browse")) {
            sendText(output, 401, "text/xml; charset=utf-8", soapError(401, "Invalid Action"));
            return;
        }

        String objectId = xmlValue(body, "ObjectID");
        boolean metadata = "BrowseMetadata".equals(xmlValue(body, "BrowseFlag"));
        List<File> files = mediaFiles();
        int startingIndex = parseInt(xmlValue(body, "StartingIndex"), 0);
        int requestedCount = parseInt(xmlValue(body, "RequestedCount"), 0);
        List<String> objects = browseObjects(files, objectId, metadata);
        int from = Math.min(startingIndex, objects.size());
        int to = requestedCount <= 0 ? objects.size()
                : (int) Math.min(objects.size(), (long) from + requestedCount);
        String didl = buildDidl(files, objects.subList(from, to), objectId, metadata);
        int returned = to - from;
        String response = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
                "<u:BrowseResponse xmlns:u=\"" + CONTENT_DIRECTORY + "\">" +
                "<Result>" + xmlEscape(didl) + "</Result><NumberReturned>" +
                returned + "</NumberReturned><TotalMatches>" + objects.size() +
                "</TotalMatches><UpdateID>1</UpdateID></u:BrowseResponse></s:Body></s:Envelope>";
        sendText(output, 200, "text/xml; charset=utf-8", response);
    }

    private void handleConnectionManager(HttpRequest request, OutputStream output)
            throws IOException {
        String action = request.headers.get("soapaction");
        if (action != null && action.toLowerCase(Locale.US).contains("#getprotocolinfo")) {
            String response = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                    "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">" +
                    "<s:Body><u:GetProtocolInfoResponse xmlns:u=\"" + CONNECTION_MANAGER +
                    "\"><Source>http-get:*:video/*:*</Source><Sink></Sink>" +
                    "</u:GetProtocolInfoResponse></s:Body></s:Envelope>";
            sendText(output, 200, "text/xml; charset=utf-8", response);
        } else {
            sendText(output, 200, "text/xml; charset=utf-8", soapError(401, "Invalid Action"));
        }
    }

    private String descriptionXml() {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">" +
                "<specVersion><major>1</major><minor>0</minor></specVersion>" +
                "<device><deviceType>" + DEVICE_TYPE + "</deviceType>" +
                "<friendlyName>Offline TV Server</friendlyName>" +
                "<manufacturer>Offline TV Server</manufacturer>" +
                "<modelName>Offline TV Server</modelName><UDN>uuid:" + uuid + "</UDN>" +
                "<serviceList><service><serviceType>" + CONTENT_DIRECTORY +
                "</serviceType><serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>" +
                "<SCPDURL>/contentdirectory.xml</SCPDURL>" +
                "<controlURL>/control/contentdirectory</controlURL>" +
                "<eventSubURL>/event/contentdirectory</eventSubURL></service>" +
                "<service><serviceType>" + CONNECTION_MANAGER +
                "</serviceType><serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>" +
                "<SCPDURL>/connectionmanager.xml</SCPDURL>" +
                "<controlURL>/control/connectionmanager</controlURL>" +
                "<eventSubURL>/event/connectionmanager</eventSubURL></service></serviceList>" +
                "</device></root>";
    }

    private String contentDirectoryXml() {
        return "<?xml version=\"1.0\"?>" +
                "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion>" +
                "<major>1</major><minor>0</minor></specVersion><actionList>" +
                "<action><name>Browse</name><argumentList>" +
                "<argument><name>ObjectID</name><direction>in</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_ObjectID</relatedStateVariable></argument>" +
                "<argument><name>BrowseFlag</name><direction>in</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_BrowseFlag</relatedStateVariable></argument>" +
                "<argument><name>Filter</name><direction>in</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_Filter</relatedStateVariable></argument>" +
                "<argument><name>StartingIndex</name><direction>in</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_Index</relatedStateVariable></argument>" +
                "<argument><name>RequestedCount</name><direction>in</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>" +
                "<argument><name>SortCriteria</name><direction>in</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_SortCriteria</relatedStateVariable></argument>" +
                "<argument><name>Result</name><direction>out</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable></argument>" +
                "<argument><name>NumberReturned</name><direction>out</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>" +
                "<argument><name>TotalMatches</name><direction>out</direction>" +
                "<relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>" +
                "<argument><name>UpdateID</name><direction>out</direction>" +
                "<relatedStateVariable>SystemUpdateID</relatedStateVariable></argument>" +
                "</argumentList></action></actionList><serviceStateTable>" +
                "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ObjectID</name>" +
                "<dataType>string</dataType></stateVariable>" +
                "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_BrowseFlag</name>" +
                "<dataType>string</dataType></stateVariable>" +
                "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Filter</name>" +
                "<dataType>string</dataType></stateVariable>" +
                "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Index</name>" +
                "<dataType>ui4</dataType></stateVariable>" +
                "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Count</name>" +
                "<dataType>ui4</dataType></stateVariable>" +
                "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_SortCriteria</name>" +
                "<dataType>string</dataType></stateVariable>" +
                "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Result</name>" +
                "<dataType>string</dataType></stateVariable>" +
                "<stateVariable sendEvents=\"yes\"><name>SystemUpdateID</name>" +
                "<dataType>ui4</dataType><defaultValue>1</defaultValue></stateVariable>" +
                "</serviceStateTable></scpd>";
    }

    private String connectionManagerXml() {
        return "<?xml version=\"1.0\"?>" +
                "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion>" +
                "<major>1</major><minor>0</minor></specVersion><actionList>" +
                "<action><name>GetProtocolInfo</name><argumentList>" +
                "<argument><name>Source</name><direction>out</direction>" +
                "<relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument>" +
                "<argument><name>Sink</name><direction>out</direction>" +
                "<relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument>" +
                "</argumentList></action></actionList><serviceStateTable>" +
                "<stateVariable sendEvents=\"yes\"><name>SourceProtocolInfo</name>" +
                "<dataType>string</dataType></stateVariable>" +
                "<stateVariable sendEvents=\"yes\"><name>SinkProtocolInfo</name>" +
                "<dataType>string</dataType></stateVariable></serviceStateTable></scpd>";
    }

    private List<String> browseObjects(List<File> files, String objectId, boolean metadata) {
        List<String> objects = new ArrayList<>();
        if (metadata) {
            if ("0".equals(objectId) || "1".equals(objectId) || objectId.startsWith("file:")) {
                objects.add(objectId);
            }
        } else if ("0".equals(objectId)) {
            objects.add("1");
        } else if ("1".equals(objectId)) {
            for (File file : files) {
                objects.add("file:" + encodePath(file.getName()));
            }
        }
        return objects;
    }

    private String buildDidl(List<File> files, List<String> objects,
                             String objectId, boolean metadata) {
        StringBuilder didl = new StringBuilder(
                "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">");
        if (metadata && ("0".equals(objectId) || "1".equals(objectId))) {
            String title = "0".equals(objectId) ? "Offline TV Server" : "Videos";
            int childCount = "0".equals(objectId) ? 1 : files.size();
            didl.append("<container id=\"").append(objectId).append("\" parentID=\"")
                    .append("0".equals(objectId) ? "-1" : "0")
                    .append("\" restricted=\"1\" childCount=\"").append(childCount)
                    .append("\"><dc:title>").append(title).append("</dc:title>")
                    .append("<upnp:class>object.container.storageFolder</upnp:class></container>");
            return didl.append("</DIDL-Lite>").toString();
        }
        String host = localAddress();
        for (String id : objects) {
            if ("1".equals(id)) {
                didl.append("<container id=\"1\" parentID=\"0\" restricted=\"1\" childCount=\"")
                        .append(files.size()).append("\"><dc:title>Videos</dc:title>")
                        .append("<upnp:class>object.container.storageFolder</upnp:class></container>");
                continue;
            }
            String encodedName;
            try {
                encodedName = id.startsWith("file:")
                        ? URLDecoder.decode(id.substring(5).replace("+", "%2B"), "UTF-8") : "";
            } catch (Exception error) {
                continue;
            }
            File file = new File(directory, encodedName);
            if (!file.isFile()) {
                continue;
            }
            String name = file.getName();
            String url = "http://" + host + ":" + port + "/media/" + encodePath(name);
            String mime = mimeType(name);
            didl.append("<item id=\"").append(xmlEscape(id))
                    .append("\" parentID=\"1\" restricted=\"1\"><dc:title>")
                    .append(xmlEscape(name)).append("</dc:title>")
                    .append("<upnp:class>object.item.videoItem</upnp:class><res protocolInfo=\"")
                    .append(xmlEscape("http-get:*:" + mime + ":*")).append("\" size=\"")
                    .append(file.length()).append("\">").append(xmlEscape(url))
                    .append("</res></item>");
        }
        return didl.append("</DIDL-Lite>").toString();
    }

    private void sendMedia(HttpRequest request, String encodedName, OutputStream output,
                           boolean headOnly) throws Exception {
        String name = URLDecoder.decode(encodedName.replace("+", "%2B"), "UTF-8");
        File file = new File(directory, name);
        if (!file.isFile() || !file.getCanonicalFile().getParentFile()
                .equals(directory.getCanonicalFile())) {
            sendText(output, 404, "text/plain; charset=utf-8", "Not found");
            return;
        }
        long start = 0;
        long end = file.length() - 1;
        int status = 200;
        String range = request.headers.get("range");
        if (range != null && range.startsWith("bytes=")) {
            String[] parts = range.substring(6).split("-", 2);
            try {
                start = Long.parseLong(parts[0]);
                if (parts.length > 1 && !parts[1].isEmpty()) {
                    end = Long.parseLong(parts[1]);
                }
                if (start < 0 || start >= file.length() || end < start) {
                    sendText(output, 416, "text/plain; charset=utf-8", "Invalid range");
                    return;
                }
                end = Math.min(end, file.length() - 1);
                status = 206;
            } catch (NumberFormatException error) {
                sendText(output, 416, "text/plain; charset=utf-8", "Invalid range");
                return;
            }
        }
        long length = file.length() == 0 ? 0 : end - start + 1;
        String reason = status == 206 ? "Partial Content" : "OK";
        StringBuilder headers = new StringBuilder("HTTP/1.1 ").append(status).append(' ')
                .append(reason).append("\r\nContent-Type: ").append(mimeType(name))
                .append("\r\nContent-Length: ").append(length)
                .append("\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
                .append("transferMode.dlna.org: Streaming\r\n")
                .append("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;")
                .append("DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n");
        if (status == 206) {
            headers.append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(file.length()).append("\r\n");
        }
        output.write(headers.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
        if (!headOnly && length > 0) {
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                input.seek(start);
                byte[] buffer = new byte[64 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) {
                        break;
                    }
                    output.write(buffer, 0, count);
                    remaining -= count;
                }
            }
        }
        output.flush();
    }

    private void serveSsdp() {
        MulticastSocket socket = null;
        try {
            socket = new MulticastSocket(SSDP_PORT);
            socket.setReuseAddress(true);
            socket.setSoTimeout(1000);
            InetAddress group = InetAddress.getByName(SSDP_ADDRESS);
            socket.joinGroup(group);
            long lastNotify = 0;
            byte[] buffer = new byte[4096];
            while (!closed) {
                long now = System.currentTimeMillis();
                if (now - lastNotify > 60_000) {
                    sendAlive(socket, group);
                    lastNotify = now;
                }
                try {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    socket.receive(packet);
                    String message = new String(packet.getData(), packet.getOffset(),
                            packet.getLength(), StandardCharsets.US_ASCII);
                    if (message.toUpperCase(Locale.US).contains("M-SEARCH")) {
                        respondToSearch(socket, packet, message);
                    }
                } catch (java.net.SocketTimeoutException ignored) {
                }
            }
            socket.leaveGroup(group);
        } catch (Exception error) {
            if (!closed) {
                Log.e(TAG, "SSDP discovery is unavailable", error);
            }
        } finally {
            if (socket != null) {
                socket.close();
            }
        }
    }

    private void respondToSearch(MulticastSocket socket, DatagramPacket request, String message)
            throws IOException {
        Matcher matcher = Pattern.compile("(?im)^ST:\\s*(.+?)\\s*$").matcher(message);
        if (!matcher.find()) {
            return;
        }
        String requested = matcher.group(1).trim();
        List<String> targets = new ArrayList<>();
        if ("ssdp:all".equalsIgnoreCase(requested)) {
            targets.add("upnp:rootdevice");
            targets.add(DEVICE_TYPE);
            targets.add(CONTENT_DIRECTORY);
            targets.add(CONNECTION_MANAGER);
        } else if ("upnp:rootdevice".equalsIgnoreCase(requested) ||
                DEVICE_TYPE.equalsIgnoreCase(requested) ||
                CONTENT_DIRECTORY.equalsIgnoreCase(requested) ||
                CONNECTION_MANAGER.equalsIgnoreCase(requested)) {
            targets.add(requested);
        } else {
            return;
        }
        for (String target : targets) {
            String usn = target.equals("upnp:rootdevice")
                    ? "uuid:" + uuid + "::upnp:rootdevice"
                    : target.startsWith("uuid:") ? target : "uuid:" + uuid + "::" + target;
            String response = "HTTP/1.1 200 OK\r\n" +
                    "CACHE-CONTROL: max-age=1800\r\n" +
                    "EXT:\r\n" +
                    "LOCATION: http://" + localAddress() + ":" + port +
                    "/description.xml\r\n" +
                    "SERVER: Android/9 UPnP/1.0 OfflineTVServer/1.0\r\n" +
                    "ST: " + target + "\r\n" +
                    "USN: " + usn + "\r\n\r\n";
            byte[] bytes = response.getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(bytes, bytes.length,
                    request.getAddress(), request.getPort()));
        }
    }

    private void sendAlive(MulticastSocket socket, InetAddress group) throws IOException {
        String[] targets = {"upnp:rootdevice", DEVICE_TYPE, CONTENT_DIRECTORY, CONNECTION_MANAGER};
        for (String target : targets) {
            String usn = target.equals("upnp:rootdevice")
                    ? "uuid:" + uuid + "::upnp:rootdevice" : "uuid:" + uuid + "::" + target;
            String message = "NOTIFY * HTTP/1.1\r\n" +
                    "HOST: " + SSDP_ADDRESS + ":" + SSDP_PORT + "\r\n" +
                    "CACHE-CONTROL: max-age=1800\r\n" +
                    "LOCATION: http://" + localAddress() + ":" + port + "/description.xml\r\n" +
                    "NT: " + target + "\r\nNTS: ssdp:alive\r\n" +
                    "SERVER: Android/9 UPnP/1.0 OfflineTVServer/1.0\r\n" +
                    "USN: " + usn + "\r\n\r\n";
            byte[] bytes = message.getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(bytes, bytes.length, group, SSDP_PORT));
        }
    }

    private List<File> mediaFiles() {
        File[] entries = directory.listFiles();
        List<File> files = new ArrayList<>();
        if (entries != null) {
            for (File entry : entries) {
                if (entry.isFile() && !entry.getName().endsWith(".part")) {
                    files.add(entry);
                }
            }
        }
        return files;
    }

    private String localAddress() {
        try {
            android.net.wifi.WifiManager wifi = (android.net.wifi.WifiManager)
                    context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null && wifi.isWifiEnabled()) {
                int ip = wifi.getConnectionInfo().getIpAddress();
                if (ip != 0) {
                    return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." +
                            ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
                }
            }
        } catch (Exception error) {
            Log.w(TAG, "Could not read Wi-Fi address", error);
        }
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress address : Collections.list(network.getInetAddresses())) {
                    if (!address.isLoopbackAddress() &&
                            address.getHostAddress().indexOf(':') < 0) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (Exception error) {
            Log.w(TAG, "Could not find a local network address", error);
        }
        return "127.0.0.1";
    }

    private static String readBody(HttpRequest request) throws IOException {
        long length = request.contentLength();
        if (length > 1_000_000) {
            throw new IOException("SOAP request is too large");
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream((int) length);
        byte[] buffer = new byte[8192];
        long remaining = length;
        while (remaining > 0) {
            int count = request.body.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) {
                throw new IOException("Incomplete SOAP request");
            }
            body.write(buffer, 0, count);
            remaining -= count;
        }
        return new String(body.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String xmlValue(String xml, String tag) {
        Matcher matcher = Pattern.compile("(?is)<(?:[\\w.-]+:)?" + Pattern.quote(tag) +
                "\\b[^>]*>(.*?)</(?:[\\w.-]+:)?" + Pattern.quote(tag) + "\\s*>")
                .matcher(xml);
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Math.max(0, Integer.parseInt(value));
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private static String soapError(int code, String description) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">" +
                "<s:Body><s:Fault><faultcode>s:Client</faultcode>" +
                "<faultstring>UPnPError</faultstring><detail><UPnPError " +
                "xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>" + code +
                "</errorCode><errorDescription>" + description +
                "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>";
    }

    private static String mimeType(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".wmv")) return "video/x-ms-wmv";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mpeg") || lower.endsWith(".mpg")) return "video/mpeg";
        if (lower.endsWith(".3gp")) return "video/3gpp";
        return "application/octet-stream";
    }

    private static String encodePath(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (Exception error) {
            return value;
        }
    }

    private static String xmlEscape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static void sendText(OutputStream output, int status, String type, String body)
            throws IOException {
        sendText(output, status, type, body, "");
    }

    private static void sendText(OutputStream output, int status, String type, String body,
                                 String extraHeaders) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 401 ? "Unauthorized" :
                status == 404 ? "Not Found" : "Error";
        output.write(("HTTP/1.1 " + status + " " + reason + "\r\n" +
                "Content-Type: " + type + "\r\n" +
                "Content-Length: " + bytes.length + "\r\n" +
                "Connection: close\r\n" + extraHeaders + "\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        output.write(bytes);
        output.flush();
    }
}
