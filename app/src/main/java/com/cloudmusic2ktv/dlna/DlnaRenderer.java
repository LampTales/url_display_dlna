package com.cloudmusic2ktv.dlna;

import android.util.Log;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.ParserConfigurationException;

public final class DlnaRenderer {
    private static final Logger LOGGER = Logger.getLogger("UrlDisplayDlna");
    private static final String AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final int HTTP_TIMEOUT_MS = 3000;
    private static final int DESCRIPTION_ATTEMPTS = 3;
    private static final int DESCRIPTION_RETRY_DELAY_MS = 250;
    private static final String SSDP_HOST = "239.255.255.250:1900";
    private static final int PREFERRED_SSDP_SOURCE_PORT = 2235;
    private static final long DISCOVERY_CACHE_TTL_MS = 30_000L;
    private static final Map<String, DiscoveryCandidate> DISCOVERY_CACHE = new LinkedHashMap<>();
    private static final Pattern UUID_PATTERN = Pattern.compile("uuid:[^:>\\s]+", Pattern.CASE_INSENSITIVE);
    private static final String[] DISCOVERY_TYPES = {
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "upnp:rootdevice",
            "ssdp:all"
    };

    public final String name;
    public final String location;
    public final String controlUrl;
    /** True when the device description contained a usable AVTransport service. */
    public final boolean descriptionComplete;
    /** Human-readable diagnostic detail for devices retained from SSDP only. */
    public final String discoveryDetail;

    DlnaRenderer(String name, String location, String controlUrl) {
        this(name, location, controlUrl, controlUrl != null, null);
    }

    private DlnaRenderer(String name, String location, String controlUrl,
                         boolean descriptionComplete, String discoveryDetail) {
        this.name = name;
        this.location = location;
        this.controlUrl = controlUrl;
        this.descriptionComplete = descriptionComplete;
        this.discoveryDetail = discoveryDetail;
    }

    public static List<DlnaRenderer> discover(int timeoutMs) throws IOException {
        return discover(timeoutMs, available -> { });
    }

    /** Calls onAvailable on the discovery thread with a fresh usable-device snapshot. */
    public static List<DlnaRenderer> discover(int timeoutMs, Consumer<List<DlnaRenderer>> onAvailable) throws IOException {
        try (DescriptionResolver resolver = new DescriptionResolver(onAvailable)) {
            return discoverWithResolver(timeoutMs, resolver);
        }
    }

    private static List<DlnaRenderer> discoverWithResolver(int timeoutMs, DescriptionResolver resolver) throws IOException {
        synchronized (DISCOVERY_CACHE) {
            long now = System.currentTimeMillis();
            DISCOVERY_CACHE.entrySet().removeIf(entry -> now - entry.getValue().seenAt > DISCOVERY_CACHE_TTL_MS);
            for (Map.Entry<String, DiscoveryCandidate> entry : DISCOVERY_CACHE.entrySet()) {
                resolver.accept(entry.getValue().copy());
            }
        }
        InetAddress multicast = InetAddress.getByName("239.255.255.250");

        DatagramSocket discoverySocket;
        try {
            // Platinum, which OPPO Video uses, searches from UDP/2235. A few
            // older renderers incorrectly send their response only to that
            // source port, so prefer it and fall back if it is occupied.
            discoverySocket = new DatagramSocket(PREFERRED_SSDP_SOURCE_PORT);
        } catch (IOException occupied) {
            discoverySocket = new DatagramSocket();
        }
        MulticastSocket notifySocket = null;
        try {
            // Renderers such as Pure K announce themselves with ssdp:alive
            // instead of replying to every M-SEARCH. Listen on the SSDP
            // multicast port as well as the search source port.
            notifySocket = new MulticastSocket(1900);
            notifySocket.setReuseAddress(true);
            notifySocket.joinGroup(multicast);
        } catch (IOException error) {
            LOGGER.log(Level.FINE, "Unable to join the SSDP multicast group", error);
            if (notifySocket != null) notifySocket.close();
            notifySocket = null;
        }
        try (DatagramSocket socket = discoverySocket) {
            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            long nextSearch = 0;
            while (System.nanoTime() < deadline) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("搜索已取消");
                resolver.drain();
                // Some renderers only answer rootdevice/ssdp:all and some do
                // not answer the first M-SEARCH at all. Re-send the complete
                // set periodically, as common mobile DLNA clients do.
                long now = System.nanoTime();
                if (now >= nextSearch) {
                    for (String searchType : DISCOVERY_TYPES) {
                        byte[] requestBytes = searchRequest(searchType).getBytes(StandardCharsets.US_ASCII);
                        socket.send(new DatagramPacket(requestBytes, requestBytes.length, multicast, 1900));
                        if (notifySocket != null) {
                            notifySocket.send(new DatagramPacket(requestBytes, requestBytes.length, multicast, 1900));
                        }
                    }
                    nextSearch = now + 1_200_000_000L;
                }
                long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
                long untilNextSearchMs = (nextSearch - System.nanoTime()) / 1_000_000L;
                int waitMs = (int) Math.max(1, Math.min(remainingMs, untilNextSearchMs));
                boolean received = false;
                socket.setSoTimeout(Math.min(waitMs, 100));
                try {
                    receiveCandidate(socket, resolver);
                    received = true;
                } catch (SocketTimeoutException ignored) { }
                if (!received && notifySocket != null) {
                    notifySocket.setSoTimeout(Math.min(waitMs, 100));
                    try {
                        receiveCandidate(notifySocket, resolver);
                    } catch (SocketTimeoutException ignored) { }
                }
            }
        } finally {
            if (notifySocket != null) notifySocket.close();
        }

        // Descriptions run concurrently with SSDP. Keep the search active until
        // outstanding descriptions/retries finish, publishing each success early.
        synchronized (DISCOVERY_CACHE) {
            DISCOVERY_CACHE.clear();
            for (Map.Entry<String, DiscoveryCandidate> entry : resolver.candidates.entrySet())
                DISCOVERY_CACHE.put(entry.getKey(), entry.getValue().copy());
        }
        return resolver.finish();
    }

    /** Single owner (the discovery thread); HTTP workers only read candidate copies. */
    static final class DescriptionResolver implements AutoCloseable {
        final Map<String, DiscoveryCandidate> candidates = new LinkedHashMap<>();
        private final Map<String, DiscoveryCandidate> scheduled = new LinkedHashMap<>();
        private final Map<String, DlnaRenderer> results = new LinkedHashMap<>();
        private final ExecutorService workers = Executors.newFixedThreadPool(4);
        private final CompletionService<DescriptionResult> completed = new ExecutorCompletionService<>(workers);
        private final Consumer<List<DlnaRenderer>> onAvailable;
        private int pending;

        DescriptionResolver(Consumer<List<DlnaRenderer>> onAvailable) { this.onAvailable = onAvailable; }

        void accept(DiscoveryCandidate candidate) {
            String key = candidate.key();
            DiscoveryCandidate previous = candidates.get(key);
            if (previous == null) candidates.put(key, candidate);
            else { previous.merge(candidate); candidate = previous; }
            DiscoveryCandidate existing = scheduled.get(key);
            if (existing != null && existing.location.equals(candidate.location)) return;
            DiscoveryCandidate snapshot = candidate.copy();
            scheduled.put(key, snapshot);
            // A changed LOCATION must be validated again; old in-flight replies
            // are ignored even when they complete after the replacement.
            if (results.remove(key) != null) publish();
            pending++;
            completed.submit(() -> {
                try { return new DescriptionResult(key, snapshot, fromDescriptionWithRetry(snapshot), null); }
                catch (IOException error) { return new DescriptionResult(key, snapshot, null, error); }
            });
        }

        void drain() throws IOException {
            Future<DescriptionResult> future;
            while ((future = completed.poll()) != null) collect(future);
        }

        List<DlnaRenderer> finish() throws IOException {
            try {
                while (pending > 0) collect(completed.take());
                return new ArrayList<>(results.values());
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("搜索已取消");
            }
        }

        private void collect(Future<DescriptionResult> future) throws IOException {
            try {
                DescriptionResult result = future.get();
                pending--;
                if (scheduled.get(result.key) != result.candidate) return;
                DlnaRenderer renderer = result.renderer;
                if (result.error != null) {
                    renderer = incompleteRenderer(candidates.get(result.key), result.error);
                    LOGGER.log(Level.WARNING, "Unable to read renderer description at " + result.candidate.location, result.error);
                }
                if (renderer != null) {
                    results.put(result.key, renderer);
                    if (renderer.descriptionComplete && renderer.controlUrl != null) publish();
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("搜索已取消");
            } catch (ExecutionException error) {
                throw new IOException("设备描述处理失败", error.getCause());
            }
        }

        private void publish() {
            List<DlnaRenderer> available = new ArrayList<>();
            for (DlnaRenderer renderer : results.values())
                if (renderer.descriptionComplete && renderer.controlUrl != null) available.add(renderer);
            onAvailable.accept(available);
        }

        @Override public void close() { workers.shutdownNow(); }
    }

    private static final class DescriptionResult {
        final String key;
        final DiscoveryCandidate candidate;
        final DlnaRenderer renderer;
        final IOException error;
        DescriptionResult(String key, DiscoveryCandidate candidate, DlnaRenderer renderer, IOException error) {
            this.key = key; this.candidate = candidate; this.renderer = renderer; this.error = error;
        }
    }

    private static DlnaRenderer fromDescriptionWithRetry(DiscoveryCandidate candidate) throws IOException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= DESCRIPTION_ATTEMPTS; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("搜索已取消");
            try {
                return fromDescription(candidate.location);
            } catch (IOException error) {
                lastError = error;
                if (attempt < DESCRIPTION_ATTEMPTS) {
                    try {
                        Thread.sleep(DESCRIPTION_RETRY_DELAY_MS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw error;
                    }
                }
            }
        }
        throw lastError;
    }

    private static void receiveCandidate(DatagramSocket socket, DescriptionResolver resolver) throws IOException {
        byte[] responseBytes = new byte[4096];
        DatagramPacket response = new DatagramPacket(responseBytes, responseBytes.length);
        socket.receive(response);
        String headers = new String(response.getData(), 0, response.getLength(), StandardCharsets.ISO_8859_1);
        String location = header(headers, "location");
        if (location != null) {
            DiscoveryCandidate candidate = new DiscoveryCandidate(location,
                    header(headers, "usn"), header(headers, "st"), header(headers, "nt"),
                    header(headers, "server"), header(headers, "x-user-agent"),
                    response.getAddress().getHostAddress());
            resolver.accept(candidate);
            Log.d("UrlDisplayDlna", "SSDP response from "
                    + response.getAddress().getHostAddress()
                    + " ST=" + header(headers, "st")
                    + " USN=" + header(headers, "usn")
                    + " LOCATION=" + location);
        }
    }

    private static String searchRequest(String searchType) {
        return "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: " + SSDP_HOST + "\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: 3\r\n"
                + "ST: " + searchType + "\r\n"
                + "CONNECTION: close\r\n"
                + "USER-AGENT: UPnP/1.0 DLNADOC/1.50 Platinum/1.0.5.13\r\n\r\n";
    }

    private static DlnaRenderer fromDescription(String location) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(location).openConnection();
        connection.setConnectTimeout(HTTP_TIMEOUT_MS);
        connection.setReadTimeout(HTTP_TIMEOUT_MS);
        connection.setRequestProperty("Accept", "text/xml, application/xml, */*;q=0.1");
        connection.setRequestProperty("User-Agent", "UPnP/1.0 DLNADOC/1.50 Platinum/1.0.5.13");
        connection.setRequestProperty("Connection", "close");
        try {
            int status = connection.getResponseCode();
            LOGGER.fine("Renderer description " + location
                    + " HTTP=" + status
                    + " Content-Type=" + connection.getHeaderField("Content-Type"));
            if (status < 200 || status >= 300) {
                throw new IOException("设备描述请求失败（HTTP " + status + "）");
            }
            if (status == HttpURLConnection.HTTP_NO_CONTENT) {
                throw new IOException("设备描述请求返回 HTTP 204");
            }
            InputStream input = connection.getInputStream();
            if (input == null) throw new IOException("设备描述响应为空");
            try (InputStream body = input) {
            DlnaRenderer renderer = parseDescription(location, body);
            if (renderer == null) {
                LOGGER.warning("Renderer description has no AVTransport service: " + location);
                throw new IOException("设备描述中没有 AVTransport 服务");
            }
            return renderer;
            }
        } finally {
            connection.disconnect();
        }
    }

    private static DlnaRenderer incompleteRenderer(DiscoveryCandidate candidate, IOException error) {
        if (!candidate.advertisesAvTransport()) return null;
        String name = candidate.displayName();
        String control = candidate.isPureK() ? candidate.locationFor("/AVTransport/action") : null;
        String detail = control == null ? "设备描述不可用，已保留 SSDP 候选" : "设备描述不可用，已使用兼容控制端点";
        LOGGER.warning("Keeping incomplete renderer " + name + ": " + error.getMessage());
        return new DlnaRenderer(name, candidate.location, control, false, detail);
    }

    static DlnaRenderer incompleteFromSsdp(String location, String usn, String st, String server,
                                            String xUserAgent) {
        DiscoveryCandidate candidate = new DiscoveryCandidate(location, usn, st, null, server, xUserAgent, null);
        return incompleteRenderer(candidate, new IOException("test"));
    }

    static final class DiscoveryCandidate {
        String location, usn, st, nt, server, xUserAgent, sourceAddress;
        boolean avTransportSeen;
        long seenAt;

        DiscoveryCandidate(String location, String usn, String st, String nt, String server,
                           String xUserAgent, String sourceAddress) {
            this.location = location; this.usn = usn; this.st = st; this.nt = nt;
            this.server = server; this.xUserAgent = xUserAgent; this.sourceAddress = sourceAddress;
            this.avTransportSeen = containsAvTransport(st) || containsAvTransport(nt) || containsAvTransport(usn);
            this.seenAt = System.currentTimeMillis();
        }

        DiscoveryCandidate copy() {
            DiscoveryCandidate copy = new DiscoveryCandidate(location, usn, st, nt, server, xUserAgent, sourceAddress);
            copy.avTransportSeen = avTransportSeen;
            copy.seenAt = seenAt;
            return copy;
        }

        String key() {
            Matcher matcher = UUID_PATTERN.matcher(usn == null ? "" : usn);
            return matcher.find() ? matcher.group().toLowerCase(Locale.ROOT) : location;
        }

        void merge(DiscoveryCandidate other) {
            if (other.location != null) location = other.location;
            if (other.usn != null) usn = other.usn;
            if (other.st != null) st = other.st;
            if (other.nt != null) nt = other.nt;
            if (other.server != null) server = other.server;
            if (other.xUserAgent != null) xUserAgent = other.xUserAgent;
            if (other.sourceAddress != null) sourceAddress = other.sourceAddress;
            avTransportSeen |= other.avTransportSeen;
            seenAt = System.currentTimeMillis();
        }

        boolean advertisesAvTransport() {
            return avTransportSeen;
        }

        private static boolean containsAvTransport(String value) {
            return value != null && value.toLowerCase(Locale.ROOT).contains("avtransport:1");
        }

        boolean isPureK() {
            String values = (server == null ? "" : server) + " " + (xUserAgent == null ? "" : xUserAgent);
            String lower = values.toLowerCase(Locale.ROOT);
            return lower.contains("redsonic") || lower.contains("portable sdk for upnp devices/1.6.25");
        }

        String displayName() {
            String suffix = sourceAddress == null ? "" : " · " + sourceAddress;
            return isPureK() ? "纯K屏幕（描述不可用）" + suffix : "DLNA 设备（描述不可用）" + suffix;
        }

        String locationFor(String path) {
            try { return new URL(location).toString().replaceFirst("/[^/]*$", path); }
            catch (Exception ignored) { return null; }
        }
    }

    static DlnaRenderer parseDescription(String location, InputStream input) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // UPnP descriptions use XML namespaces. Without this flag the
            // getElementsByTagNameNS queries silently miss AVTransport services.
            factory.setNamespaceAware(true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("External entities are not supported in DLNA descriptions");
            });
            Document document = builder.parse(input);
            Element root = document.getDocumentElement();
            if (document.getDoctype() != null) {
                throw new IOException("DLNA device descriptions must not contain a DOCTYPE");
            }
            String name = text(root, "friendlyName");
            String urlBase = text(root, "URLBase");
            URL base = new URL(location);
            if (urlBase != null && !urlBase.isEmpty()) {
                base = new URL(base, urlBase);
            }
            NodeList services = root.getElementsByTagNameNS("*", "service");
            for (int index = 0; index < services.getLength(); index++) {
                Element service = (Element) services.item(index);
                if (AV_TRANSPORT.equals(text(service, "serviceType"))) {
                    String controlPath = text(service, "controlURL");
                    if (controlPath != null && !controlPath.isEmpty()) {
                        return new DlnaRenderer(name, location, new URL(base, controlPath).toString());
                    }
                }
            }
            return null;
        } catch (ParserConfigurationException | SAXException error) {
            throw new IOException("无法解析 DLNA 设备描述", error);
        }
    }

    private static String text(Element element, String tag) {
        NodeList matches = element.getElementsByTagNameNS("*", tag);
        return matches.getLength() == 0 ? null : matches.item(0).getTextContent().trim();
    }

    private static String header(String headers, String key) {
        for (String line : headers.split("\\r?\\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith(key + ":")) {
                return line.substring(key.length() + 1).trim();
            }
        }
        return null;
    }

    public void play(String mediaUrl) throws IOException {
        validateUrl(mediaUrl);
        String path = new URL(mediaUrl).getPath().toLowerCase(Locale.ROOT);
        String mime = path.endsWith(".mp4") ? "video/mp4" : path.endsWith(".ts") ? "video/MP2T" : "video/*";
        String metadata = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\""
                + " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\">"
                + "<dc:title>URL Video</dc:title><upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"http-get:*:" + mime + ":*\">"
                + escapeXml(mediaUrl) + "</res></item></DIDL-Lite>";
        soap("SetAVTransportURI",
                "<InstanceID>0</InstanceID>"
                        + "<CurrentURI>" + escapeXml(mediaUrl) + "</CurrentURI>"
                        + "<CurrentURIMetaData>" + escapeXml(metadata) + "</CurrentURIMetaData>");
        resume();
    }

    public static void validateUrl(String value) throws IOException {
        try {
            URI uri = new URI(value);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null) {
                throw new IllegalArgumentException();
            }
        } catch (Exception error) {
            throw new IOException("请输入完整的 HTTP/HTTPS 视频直链", error);
        }
    }

    public void resume() throws IOException {
        soap("Play", "<InstanceID>0</InstanceID><Speed>1</Speed>");
    }

    public void pause() throws IOException { soap("Pause", "<InstanceID>0</InstanceID>"); }

    public void stop() throws IOException { soap("Stop", "<InstanceID>0</InstanceID>"); }

    public void seek(long seconds) throws IOException {
        if (seconds < 0) throw new IOException("无效的播放位置");
        soap("Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>"
                + formatTime(seconds) + "</Target>");
    }

    public static String formatTime(long seconds) {
        if (seconds < 0) return "--:--";
        return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    static long parseTime(String value) {
        if (value == null || !value.matches("\\d+:\\d{2}:\\d{2}(\\.\\d+)?")) return -1;
        try {
            String[] parts = value.split(":");
            long hours = Long.parseLong(parts[0]);
            int minutes = Integer.parseInt(parts[1]);
            double seconds = Double.parseDouble(parts[2]);
            if (minutes >= 60 || seconds >= 60 || hours > Integer.MAX_VALUE / 3600) return -1;
            return hours * 3600 + minutes * 60 + (long) seconds;
        } catch (NumberFormatException error) { return -1; }
    }

    public static final class PlaybackInfo {
        public final String state, status;
        public final long position, duration;
        PlaybackInfo(String state, String status, long position, long duration) {
            this.state = state; this.status = status; this.position = position; this.duration = duration;
        }
    }

    public PlaybackInfo getPlaybackInfo() throws IOException {
        Element transport = soap("GetTransportInfo", "<InstanceID>0</InstanceID>");
        Element position = soap("GetPositionInfo", "<InstanceID>0</InstanceID>");
        if (transport == null || position == null || text(transport, "CurrentTransportState") == null) {
            throw new IOException("设备返回了不完整的播放状态");
        }
        return new PlaybackInfo(text(transport, "CurrentTransportState"),
                text(transport, "CurrentTransportStatus"), parseTime(text(position, "RelTime")),
                parseTime(text(position, "TrackDuration")));
    }

    private Element soap(String action, String body) throws IOException {
        String xml = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + " xmlns:u=\"" + AV_TRANSPORT + "\">"
                + body
                + "</u:" + action + "></s:Body></s:Envelope>";
        HttpURLConnection connection = (HttpURLConnection) new URL(controlUrl).openConnection();
        connection.setConnectTimeout(HTTP_TIMEOUT_MS);
        connection.setReadTimeout(HTTP_TIMEOUT_MS);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        connection.setRequestProperty("SOAPACTION", "\"" + AV_TRANSPORT + "#" + action + "\"");
        try {
            try (OutputStream output = connection.getOutputStream()) {
                output.write(xml.getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            Element root = null;
            InputStream stream = status / 100 == 2 ? connection.getInputStream() : connection.getErrorStream();
            if (stream != null) {
                try (InputStream input = stream; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (bytes.size() + count > 1024 * 1024) throw new IOException("设备响应过大");
                        bytes.write(buffer, 0, count);
                    }
                    if (bytes.size() > 0) {
                        try {
                            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                            factory.setNamespaceAware(true);
                            DocumentBuilder builder = factory.newDocumentBuilder();
                            builder.setEntityResolver((publicId, systemId) -> { throw new SAXException("External entity"); });
                            Document doc = builder.parse(new ByteArrayInputStream(bytes.toByteArray()));
                            if (doc.getDoctype() != null) throw new SAXException("DOCTYPE");
                            root = doc.getDocumentElement();
                        } catch (ParserConfigurationException | SAXException error) {
                            throw new IOException("设备 " + action + " 响应无法解析（HTTP " + status + "）", error);
                        }
                    }
                }
            }
            if (root != null && root.getElementsByTagNameNS("*", "Fault").getLength() > 0) {
                throw new IOException("设备拒绝 " + action + "：" + text(root, "errorCode")
                        + " " + text(root, "errorDescription"));
            }
            if (status / 100 != 2) {
                throw new IOException("DLNA " + action + " failed (HTTP " + status + ")");
            }
            return root;
        } finally {
            connection.disconnect();
        }
    }

    private static String escapeXml(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    @Override
    public String toString() {
        return name == null ? location : name;
    }
}
