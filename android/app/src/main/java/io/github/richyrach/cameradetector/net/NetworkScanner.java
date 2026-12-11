package io.github.richyrach.cameradetector.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Looks for cameras on the local Wi-Fi network.
 *
 * Three ways of finding them, run together:
 *  1. Listening for devices that announce themselves: ONVIF (the standard
 *     almost every IP camera speaks) and UPnP (which gives maker and model).
 *  2. Knocking on the ports cameras use: video streaming (RTSP), Dahua and
 *     Hikvision control ports, and the ports of the cheap XMeye and Tuya
 *     based Wi-Fi cameras that most "spy cams" are.
 *  3. Asking each device what it is: its streaming server's name, its web
 *     page title and server, and the name the router knows it by.
 *
 * Plain Java with no Android APIs, so it can be tested on a computer;
 * MainActivity works out which addresses to scan.
 */
public final class NetworkScanner {

    /** What an open port suggests about a device. */
    public enum Role { RTSP, HTTP, DAHUA, XMEYE, TUYA, HIKVISION_SDK, TAPO }

    public static final class Config {
        /** Ports to knock on, and what each one means. */
        public final Map<Integer, Role> ports = new LinkedHashMap<>();
        public int connectTimeoutMs = 350;
        public int readTimeoutMs = 1500;
        /** How long to listen for devices announcing themselves. */
        public int listenMs = 3000;
        /** How long to wait for devices to say what they are. */
        public int identifyMs = 8000;
        public int threads = 64;
        /** Listen for ONVIF and UPnP announcements (off in tests). */
        public boolean announcements = true;
        /** Interface to send announcements requests on (the Wi-Fi), or null. */
        public NetworkInterface iface;
        public InetAddress gateway;

        public static Config defaults() {
            Config c = new Config();
            c.ports.put(554, Role.RTSP);
            c.ports.put(8554, Role.RTSP);
            c.ports.put(80, Role.HTTP);
            c.ports.put(8080, Role.HTTP);
            c.ports.put(8000, Role.HIKVISION_SDK);
            c.ports.put(37777, Role.DAHUA);
            c.ports.put(34567, Role.XMEYE);
            c.ports.put(6668, Role.TUYA);
            c.ports.put(2020, Role.TAPO);
            return c;
        }
    }

    public interface Listener {
        /** fraction 0…1, phase is a short sentence for the person waiting. */
        void progress(double fraction, String phase);

        /** The current list (sorted, most camera-like first). */
        void devices(List<Device> devices);

        /** Called once at the end; error is null unless the scan failed. */
        void done(List<Device> devices, String error);
    }

    /** One device on the network and what was learned about it. */
    public static final class Device {
        public final String ip;
        final Set<Integer> openPorts = new java.util.TreeSet<>();
        final List<String> upnpLocations = new ArrayList<>();
        String hostname;
        String onvifName;
        String onvifHardware;
        String upnpServer;
        String upnpName;
        String upnpMaker;
        String upnpModel;
        String httpTitle;
        String httpServer;
        String httpRealm;
        String httpRedirect;
        String rtspServer;
        boolean onvif;
        boolean rtsp;
        boolean router;
        // Filled in by classify():
        int score;
        String verdict = "other";
        final List<String> evidence = new ArrayList<>();
        String webPage;

        public Device(String ip) {
            this.ip = ip;
        }

        public synchronized int score() {
            return score;
        }

        public synchronized String verdict() {
            return verdict;
        }

        public synchronized List<String> evidence() {
            return new ArrayList<>(evidence);
        }

        public synchronized Set<Integer> openPorts() {
            return new java.util.TreeSet<>(openPorts);
        }

        synchronized void addPort(int port) {
            openPorts.add(port);
        }

        /** The most useful name we have for it. */
        public synchronized String displayName() {
            if (notBlank(onvifName)) return onvifName;
            if (notBlank(upnpName)) return upnpName;
            if (notBlank(upnpMaker) || notBlank(upnpModel)) {
                return ((upnpMaker == null ? "" : upnpMaker) + " " + (upnpModel == null ? "" : upnpModel)).trim();
            }
            if (notBlank(hostname)) return hostname;
            if (notBlank(httpTitle)) return httpTitle;
            return null;
        }

        /** Everything the device said about itself, for keyword matching. */
        synchronized String allText() {
            StringBuilder sb = new StringBuilder();
            for (String s : new String[] {hostname, onvifName, onvifHardware, upnpServer, upnpName, upnpMaker,
                    upnpModel, httpTitle, httpServer, httpRealm, httpRedirect, rtspServer}) {
                if (s != null) sb.append(' ').append(s);
            }
            return sb.toString().toLowerCase(Locale.ROOT);
        }

        public synchronized String toJson() {
            StringBuilder sb = new StringBuilder("{");
            Json.field(sb, "ip", ip).append(',');
            Json.field(sb, "name", displayName()).append(',');
            Json.field(sb, "verdict", verdict).append(',');
            sb.append("\"score\":").append(score).append(',');
            Json.field(sb, "web", webPage).append(',');
            sb.append("\"ports\":[");
            boolean first = true;
            for (int p : openPorts) {
                if (!first) sb.append(',');
                sb.append(p);
                first = false;
            }
            sb.append("],\"evidence\":[");
            for (int i = 0; i < evidence.size(); i++) {
                if (i > 0) sb.append(',');
                Json.string(sb, evidence.get(i));
            }
            return sb.append("]}").toString();
        }
    }

    // ── Scanning ──────────────────────────────────────────────────────────

    static final String PHASE_LISTEN = "Listening for cameras announcing themselves…";
    static final String PHASE_KNOCK = "Checking every address on this Wi-Fi…";
    static final String PHASE_ASK = "Asking devices what they are…";

    private static final int OPEN = 1;
    private static final int REFUSED = 2; // nothing on that port, but the device is there
    private static final int NOBODY = 0;

    private final Config config;

    public NetworkScanner(Config config) {
        this.config = config;
    }

    public List<Device> scan(List<InetAddress> hosts, Listener listener, AtomicBoolean cancelled) {
        Map<String, Device> devices = new ConcurrentHashMap<>();
        Set<String> allowed = new HashSet<>();
        for (InetAddress h : hosts) allowed.add(h.getHostAddress());
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(4, config.threads));
        try {
            listener.progress(0.01, PHASE_LISTEN);
            List<Future<?>> listening = new ArrayList<>();
            if (config.announcements) {
                listening.add(pool.submit(() -> listenOnvif(devices, allowed, cancelled)));
                listening.add(pool.submit(() -> listenUpnp(devices, allowed, cancelled)));
            }

            int total = Math.max(1, hosts.size() * config.ports.size());
            AtomicInteger knocked = new AtomicInteger();
            List<Future<?>> knocks = new ArrayList<>();
            for (InetAddress host : hosts) {
                for (int port : config.ports.keySet()) {
                    knocks.add(pool.submit(() -> {
                        if (cancelled.get()) return;
                        int result = knock(host, port);
                        if (result != NOBODY) {
                            Device d = devices.computeIfAbsent(host.getHostAddress(), Device::new);
                            if (result == OPEN) d.addPort(port);
                        }
                        int n = knocked.incrementAndGet();
                        if (n % 48 == 0 || n == total) listener.progress(0.04 + 0.66 * n / total, PHASE_KNOCK);
                    }));
                }
            }
            waitFor(knocks, Long.MAX_VALUE);
            waitFor(listening, config.listenMs + 2000L);
            if (cancelled.get()) {
                List<Device> sorted = finish(devices.values());
                listener.done(sorted, null);
                return sorted;
            }
            listener.devices(finish(devices.values()));

            listener.progress(0.72, PHASE_ASK);
            List<Device> found = new ArrayList<>(devices.values());
            AtomicInteger asked = new AtomicInteger();
            List<Future<?>> asks = new ArrayList<>();
            for (Device d : found) {
                asks.add(pool.submit(() -> {
                    if (!cancelled.get()) identify(d);
                    listener.progress(0.72 + 0.27 * asked.incrementAndGet() / found.size(), PHASE_ASK);
                }));
            }
            waitFor(asks, config.identifyMs);

            List<Device> sorted = finish(devices.values());
            listener.done(sorted, null);
            return sorted;
        } catch (RuntimeException e) {
            List<Device> sorted = finish(devices.values());
            listener.done(sorted, "The scan stopped unexpectedly.");
            return sorted;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<Device> finish(Collection<Device> all) {
        List<Device> list = new ArrayList<>(all);
        String gateway = config.gateway == null ? null : config.gateway.getHostAddress();
        for (Device d : list) {
            synchronized (d) {
                d.router = d.ip.equals(gateway);
            }
            classify(d);
        }
        list.sort((a, b) -> {
            int c = Integer.compare(rank(a.verdict()), rank(b.verdict()));
            if (c != 0) return c;
            c = Integer.compare(b.score(), a.score());
            return c != 0 ? c : Long.compare(ipValue(a.ip), ipValue(b.ip));
        });
        return list;
    }

    private static int rank(String verdict) {
        switch (verdict) {
            case "likely":
                return 0;
            case "possible":
                return 1;
            case "router":
                return 3;
            default:
                return 2;
        }
    }

    private static long ipValue(String ip) {
        long v = 0;
        for (String part : ip.split("\\.")) {
            try {
                v = v * 256 + Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return v;
    }

    private static void waitFor(List<Future<?>> futures, long totalMs) {
        long end = totalMs == Long.MAX_VALUE ? Long.MAX_VALUE : System.currentTimeMillis() + totalMs;
        for (Future<?> f : futures) {
            try {
                if (end == Long.MAX_VALUE) {
                    f.get();
                } else {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) {
                        f.cancel(true);
                        continue;
                    }
                    f.get(left, TimeUnit.MILLISECONDS);
                }
            } catch (Exception e) {
                f.cancel(true);
            }
        }
    }

    /** Is something listening on host:port? */
    private int knock(InetAddress host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), config.connectTimeoutMs);
            return OPEN;
        } catch (ConnectException e) {
            String m = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            return m.contains("refused") ? REFUSED : NOBODY;
        } catch (NoRouteToHostException e) {
            return NOBODY;
        } catch (IOException e) {
            return NOBODY;
        }
    }

    /** Ask a device what it is, over the ports it has open. */
    void identify(Device d) {
        for (Map.Entry<Integer, Role> e : config.ports.entrySet()) {
            int port = e.getKey();
            if (!d.openPorts().contains(port)) continue;
            if (e.getValue() == Role.RTSP) askRtsp(d, port);
            else if (e.getValue() == Role.HTTP) askHttp(d, port);
        }
        List<String> locations;
        synchronized (d) {
            locations = new ArrayList<>(d.upnpLocations);
        }
        for (String location : locations.subList(0, Math.min(2, locations.size()))) askUpnp(d, location);
        try {
            String name = InetAddress.getByName(d.ip).getCanonicalHostName();
            if (name != null && !name.equals(d.ip)) {
                synchronized (d) {
                    d.hostname = name.replaceAll("\\.(lan|local|home|localdomain|home\\.arpa)$", "");
                }
            }
        } catch (IOException ignored) {
            // no name known
        }
    }

    private void askRtsp(Device d, int port) {
        String reply = talk(d.ip, port,
                "OPTIONS rtsp://" + d.ip + ":" + port + "/ RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: CameraDetector\r\n\r\n", 4096);
        if (reply != null && reply.startsWith("RTSP/")) {
            synchronized (d) {
                d.rtsp = true;
                String server = header(reply, "server");
                if (server != null) d.rtspServer = server;
            }
        }
    }

    private void askHttp(Device d, int port) {
        String reply = talk(d.ip, port,
                "GET / HTTP/1.0\r\nHost: " + d.ip + "\r\nUser-Agent: CameraDetector\r\nConnection: close\r\n\r\n", 32768);
        if (reply == null || !reply.startsWith("HTTP/")) return;
        synchronized (d) {
            if (d.webPage == null) d.webPage = "http://" + d.ip + (port == 80 ? "" : ":" + port) + "/";
            String server = header(reply, "server");
            if (server != null) d.httpServer = server;
            String auth = header(reply, "www-authenticate");
            if (auth != null) {
                Matcher m = Pattern.compile("realm=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE).matcher(auth);
                if (m.find()) d.httpRealm = m.group(1);
            }
            String location = header(reply, "location");
            if (location != null) d.httpRedirect = location;
            Matcher t = Pattern.compile("<title[^>]*>([^<]{1,120})</title>", Pattern.CASE_INSENSITIVE).matcher(reply);
            if (t.find()) d.httpTitle = decodeEntities(t.group(1)).trim();
        }
    }

    private void askUpnp(Device d, String location) {
        try {
            URI uri = URI.create(location);
            int port = uri.getPort() == -1 ? 80 : uri.getPort();
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
            String reply = talk(d.ip, port, "GET " + path + " HTTP/1.0\r\nHost: " + d.ip + ":" + port
                    + "\r\nUser-Agent: CameraDetector\r\nConnection: close\r\n\r\n", 65536);
            if (reply == null) return;
            UpnpInfo info = parseUpnpDescription(reply);
            synchronized (d) {
                if (info.name != null) d.upnpName = info.name;
                if (info.maker != null) d.upnpMaker = info.maker;
                if (info.model != null) d.upnpModel = info.model;
            }
        } catch (IllegalArgumentException ignored) {
            // bad URL
        }
    }

    /** Send a request, return up to `limit` bytes of the reply (or null). */
    private String talk(String ip, int port, String request, int limit) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), Math.max(config.connectTimeoutMs * 3, 1000));
            s.setSoTimeout(config.readTimeoutMs);
            OutputStream out = s.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            long end = System.currentTimeMillis() + config.readTimeoutMs;
            while (buf.size() < limit && System.currentTimeMillis() < end) {
                int n;
                try {
                    n = in.read(chunk, 0, Math.min(chunk.length, limit - buf.size()));
                } catch (SocketTimeoutException e) {
                    break;
                }
                if (n < 0) break;
                buf.write(chunk, 0, n);
                // RTSP replies end with a blank line and the connection stays open.
                if (request.startsWith("OPTIONS") && buf.toString("ISO-8859-1").contains("\r\n\r\n")) break;
            }
            return buf.size() == 0 ? null : buf.toString("ISO-8859-1");
        } catch (IOException e) {
            return null;
        }
    }

    // ── Announcements ─────────────────────────────────────────────────────

    private static final String MULTICAST = "239.255.255.250";

    private void listenOnvif(Map<String, Device> devices, Set<String> allowed, AtomicBoolean cancelled) {
        byte[] probe = onvifProbe(UUID.randomUUID().toString()).getBytes(StandardCharsets.UTF_8);
        listen(3702, probe, cancelled, (from, text) -> {
            OnvifInfo info = parseOnvif(text);
            if (info == null || !allowed.contains(from)) return;
            Device d = devices.computeIfAbsent(from, Device::new);
            synchronized (d) {
                d.onvif = true;
                if (info.name != null) d.onvifName = info.name;
                if (info.hardware != null) d.onvifHardware = info.hardware;
            }
        });
    }

    private void listenUpnp(Map<String, Device> devices, Set<String> allowed, AtomicBoolean cancelled) {
        byte[] search = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n"
                + "MX: 2\r\nST: ssdp:all\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        listen(1900, search, cancelled, (from, text) -> {
            if (!allowed.contains(from) || !text.startsWith("HTTP/")) return;
            Device d = devices.computeIfAbsent(from, Device::new);
            String location = header(text, "location");
            String server = header(text, "server");
            synchronized (d) {
                if (server != null) d.upnpServer = server;
                // Only fetch descriptions from the device that answered.
                if (location != null && location.startsWith("http://" + from + ":") && !d.upnpLocations.contains(location)) {
                    d.upnpLocations.add(location);
                }
            }
        });
    }

    private interface Reply {
        void handle(String fromIp, String text);
    }

    /** Send `message` to the multicast group twice and collect replies. */
    private void listen(int port, byte[] message, AtomicBoolean cancelled, Reply reply) {
        try (MulticastSocket s = new MulticastSocket(0)) {
            if (config.iface != null) s.setNetworkInterface(config.iface);
            s.setTimeToLive(2);
            s.setSoTimeout(250);
            InetAddress group = InetAddress.getByName(MULTICAST);
            byte[] buf = new byte[16384];
            long end = System.currentTimeMillis() + config.listenMs;
            long nextSend = 0;
            int sent = 0;
            while (System.currentTimeMillis() < end && !cancelled.get()) {
                if (sent < 2 && System.currentTimeMillis() >= nextSend) {
                    s.send(new DatagramPacket(message, message.length, group, port));
                    sent++;
                    nextSend = System.currentTimeMillis() + 1000;
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                if (!(p.getAddress() instanceof Inet4Address)) continue;
                reply.handle(p.getAddress().getHostAddress(),
                        new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
            // no multicast on this network: the port knocks still run
        }
    }

    static String onvifProbe(String uuid) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\""
                + " xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\""
                + " xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\""
                + " xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\">"
                + "<e:Header><w:MessageID>uuid:" + uuid + "</w:MessageID>"
                + "<w:To e:mustUnderstand=\"true\">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To>"
                + "<w:Action e:mustUnderstand=\"true\">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action>"
                + "</e:Header><e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body>"
                + "</e:Envelope>";
    }

    // ── Parsing (package-private for tests) ───────────────────────────────

    static final class OnvifInfo {
        String name;
        String hardware;
    }

    /** An ONVIF ProbeMatch reply, or null if this isn't one. */
    static OnvifInfo parseOnvif(String xml) {
        if (!xml.contains("ProbeMatch")) return null;
        OnvifInfo info = new OnvifInfo();
        Matcher m = Pattern.compile("Scopes[^>]*>([^<]*)<").matcher(xml);
        if (m.find()) {
            for (String scope : m.group(1).trim().split("\\s+")) {
                String lower = scope.toLowerCase(Locale.ROOT);
                if (lower.startsWith("onvif://www.onvif.org/name/")) info.name = scopeValue(scope);
                else if (lower.startsWith("onvif://www.onvif.org/hardware/")) info.hardware = scopeValue(scope);
            }
        }
        return info;
    }

    private static String scopeValue(String scope) {
        String raw = scope.substring(scope.lastIndexOf('/') + 1);
        try {
            raw = URLDecoder.decode(raw, "UTF-8");
        } catch (Exception ignored) {
            // keep it raw
        }
        raw = raw.replace('_', ' ').trim();
        return raw.isEmpty() ? null : raw;
    }

    static final class UpnpInfo {
        String name;
        String maker;
        String model;
    }

    static UpnpInfo parseUpnpDescription(String xml) {
        UpnpInfo info = new UpnpInfo();
        info.name = tag(xml, "friendlyName");
        info.maker = tag(xml, "manufacturer");
        info.model = tag(xml, "modelName");
        String description = tag(xml, "modelDescription");
        if (info.model == null) info.model = description;
        return info;
    }

    private static String tag(String xml, String name) {
        Matcher m = Pattern.compile("<(?:\\w+:)?" + name + ">([^<]{1,120})</", Pattern.CASE_INSENSITIVE).matcher(xml);
        return m.find() ? decodeEntities(m.group(1)).trim() : null;
    }

    /** Value of an HTTP-style header in `text`, or null. */
    static String header(String text, String name) {
        Matcher m = Pattern.compile("(?im)^" + Pattern.quote(name) + "\\s*:\\s*(.*?)\\s*$").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String decodeEntities(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&#39;", "'").replace("&amp;", "&");
    }

    // ── Deciding what looks like a camera ─────────────────────────────────

    /** Camera makers and camera-ish words (matched as whole words). */
    private static final Pattern CAMERA_WORDS = Pattern.compile("(?<![a-z0-9])("
            + "ip ?cam(?:era)?|camera|webcam|netcam|spy ?cam|mini ?cam|cctv|nvr|dvr|ipc"
            + "|hikvision|hik-?connect|dahua|amcrest|reolink|wyze|ezviz|imou|foscam|vivotek|hanwha|wisenet"
            + "|uniview|annke|swann|lorex|eufy ?cam|arlo|dropcam|nest ?cam|tapo[ _-]?c\\d+|axis [a-z]?\\d{3,4}"
            + "|blink (?:mini|outdoor|indoor|camera)|ring (?:doorbell|stick ?up|indoor|cam)|yi ?(?:home|dome|cam)"
            + "|v380|ycc365|icsee|xmeye|hdwificam|lookcam|littlestars|camhi|ubox"
            + "|uc-httpd|app-webs|dnvrs-webs|doc/page/login"
            + ")(?![a-z0-9])");

    /** Tiny embedded web servers that many cheap cameras run. */
    private static final Pattern EMBEDDED_SERVERS = Pattern.compile("(?<![a-z0-9])(goahead|boa/|thttpd|mini_httpd|webs)(?![a-z0-9])");

    /** Things that are clearly not cameras. */
    private static final Pattern NOT_CAMERAS = Pattern.compile("(?<![a-z0-9])("
            + "printer|laserjet|officejet|deskjet|envy|epson|brother|chromecast|roku|sonos|hue bridge|playstation"
            + "|xbox|nintendo|iphone|ipad|macbook|imac|windows|android|galaxy|pixel|echo|alexa|homepod|apple tv|smart tv"
            + ")(?![a-z0-9])");

    static void classify(Device d) {
        synchronized (d) {
            int score = 0;
            List<String> ev = d.evidence;
            ev.clear();
            if (d.onvif) {
                score += 90;
                ev.add("Announces itself as a network camera (ONVIF)");
            }
            if (d.rtsp) {
                score += 70;
                ev.add("Streams video (it answers on a video stream port, RTSP)");
            }
            String text = d.allText();
            Matcher cam = CAMERA_WORDS.matcher(text);
            if (cam.find()) {
                score += 60;
                ev.add("Its name or web page says “" + cam.group(1).trim() + "”");
            }
            for (int port : d.openPorts) {
                switch (port) {
                    case 37777:
                        score += 55;
                        ev.add("Port 37777 is open: used by Dahua cameras and recorders");
                        break;
                    case 34567:
                        score += 50;
                        ev.add("Port 34567 is open: used by cheap Wi-Fi cameras (XMeye)");
                        break;
                    case 6668:
                        score += 30;
                        ev.add("It's a Tuya smart-home device (port 6668): many cheap Wi-Fi spy cameras are Tuya inside");
                        break;
                    case 8000:
                        score += 15;
                        ev.add("Port 8000 is open: used by Hikvision cameras (and some other things)");
                        break;
                    case 2020:
                        score += 15;
                        ev.add("Port 2020 is open: used by TP-Link Tapo cameras");
                        break;
                    default:
                        break;
                }
                if ((port == 554 || port == 8554) && !d.rtsp) {
                    score += 30;
                    ev.add("Port " + port + " is open: the usual video stream port");
                }
            }
            if (EMBEDDED_SERVERS.matcher(text).find()) {
                score += 20;
                ev.add("Runs a tiny web server common on cheap cameras");
            }
            if (NOT_CAMERAS.matcher(text).find() && !d.onvif && !d.rtsp) score -= 50;

            d.score = Math.max(0, Math.min(100, score));
            if (d.score >= 60) d.verdict = "likely";
            else if (d.score >= 30) d.verdict = "possible";
            else if (d.router) d.verdict = "router";
            else d.verdict = "other";
            if (d.router && d.score < 60) d.verdict = "router";
        }
    }

    // ── Which addresses to scan ───────────────────────────────────────────

    /**
     * The addresses on the phone's subnet, without the phone itself. Big
     * networks (bigger than 254 addresses) are narrowed to the 254 addresses
     * around the phone, so a scan finishes in seconds.
     */
    public static List<InetAddress> hostsAround(Inet4Address self, int prefix) {
        List<InetAddress> hosts = new ArrayList<>();
        if (prefix > 30 || prefix < 0) return hosts;
        int bits = Math.max(prefix, 24);
        byte[] b = self.getAddress();
        long ip = ((b[0] & 0xffL) << 24) | ((b[1] & 0xffL) << 16) | ((b[2] & 0xffL) << 8) | (b[3] & 0xffL);
        long mask = (0xffffffffL << (32 - bits)) & 0xffffffffL;
        long network = ip & mask;
        long broadcast = network | (~mask & 0xffffffffL);
        for (long a = network + 1; a < broadcast; a++) {
            if (a == ip) continue;
            try {
                hosts.add(InetAddress.getByAddress(new byte[] {
                        (byte) (a >> 24), (byte) (a >> 16), (byte) (a >> 8), (byte) a}));
            } catch (IOException ignored) {
                // cannot happen for 4 bytes
            }
        }
        return hosts;
    }

    static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /** Minimal JSON writing (org.json isn't available off-device). */
    static final class Json {
        static StringBuilder field(StringBuilder sb, String key, String value) {
            string(sb, key).append(':');
            if (value == null) sb.append("null");
            else string(sb, value);
            return sb;
        }

        static StringBuilder string(StringBuilder sb, String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"':
                        sb.append("\\\"");
                        break;
                    case '\\':
                        sb.append("\\\\");
                        break;
                    case '\n':
                        sb.append("\\n");
                        break;
                    case '\r':
                        sb.append("\\r");
                        break;
                    case '\t':
                        sb.append("\\t");
                        break;
                    default:
                        // Control characters, and U+2028/2029 which would break
                        // the JavaScript this JSON is pasted into.
                        if (c < 0x20 || c == ' ' || c == ' ' || c == '<' || c == '>') {
                            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
            return sb.append('"');
        }

        static String list(List<Device> devices) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < devices.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(devices.get(i).toJson());
            }
            return sb.append(']').toString();
        }
    }

    public static String toJson(List<Device> devices) {
        return Json.list(devices);
    }

    public static String jsonString(String s) {
        return Json.string(new StringBuilder(), s).toString();
    }
}
