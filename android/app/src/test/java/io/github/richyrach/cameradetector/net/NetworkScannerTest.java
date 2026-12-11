package io.github.richyrach.cameradetector.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import java.net.DatagramPacket;
import java.net.MulticastSocket;
import java.net.NetworkInterface;

import org.junit.Assume;
import org.junit.Test;

public class NetworkScannerTest {

    private static NetworkScanner.Device device(String ip) {
        return new NetworkScanner.Device(ip);
    }

    @Test
    public void onvifCameraIsLikely() {
        NetworkScanner.Device d = device("192.168.1.20");
        d.onvif = true;
        d.onvifName = "IPC";
        NetworkScanner.classify(d);
        assertEquals("likely", d.verdict());
        assertTrue(d.evidence().get(0).contains("ONVIF"));
    }

    @Test
    public void videoStreamPortIsLikely() {
        NetworkScanner.Device d = device("192.168.1.21");
        d.rtsp = true;
        d.addPort(554);
        NetworkScanner.classify(d);
        assertEquals("likely", d.verdict());
    }

    @Test
    public void tuyaDeviceAloneIsOnlyPossible() {
        NetworkScanner.Device d = device("192.168.1.22");
        d.addPort(6668);
        NetworkScanner.classify(d);
        assertEquals("possible", d.verdict());
    }

    @Test
    public void brandInWebPageCounts() {
        NetworkScanner.Device d = device("192.168.1.23");
        d.addPort(80);
        d.httpServer = "App-webs/";
        d.httpRedirect = "/doc/page/login.asp?_1700000000";
        NetworkScanner.classify(d);
        assertEquals("likely", d.verdict());
    }

    @Test
    public void printersAndPhonesAreNotCameras() {
        NetworkScanner.Device printer = device("192.168.1.30");
        printer.addPort(80);
        printer.addPort(8080);
        printer.httpTitle = "HP LaserJet Pro M404 - Home";
        printer.httpServer = "GoAhead-Webs"; // embedded server, but it says it's a printer
        NetworkScanner.classify(printer);
        assertEquals("other", printer.verdict());

        NetworkScanner.Device phone = device("192.168.1.31");
        phone.hostname = "Galaxy-S24";
        NetworkScanner.classify(phone);
        assertEquals("other", phone.verdict());
    }

    @Test
    public void routerIsLabelled() {
        NetworkScanner.Device d = device("192.168.1.1");
        d.router = true;
        d.addPort(80);
        NetworkScanner.classify(d);
        assertEquals("router", d.verdict());
    }

    @Test
    public void cameraWordsAreWholeWords() {
        NetworkScanner.Device d = device("192.168.1.40");
        d.hostname = "camerons-laptop"; // not "camera"
        d.httpTitle = "Cambridge Audio";
        NetworkScanner.classify(d);
        assertEquals("other", d.verdict());
    }

    @Test
    public void parsesOnvifReply() {
        String xml = "<?xml version=\"1.0\"?><SOAP-ENV:Envelope><SOAP-ENV:Body><d:ProbeMatches><d:ProbeMatch>"
                + "<d:Types>dn:NetworkVideoTransmitter</d:Types>"
                + "<d:Scopes>onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/name/Mini%20Spy_Cam"
                + " onvif://www.onvif.org/hardware/HI3518E onvif://www.onvif.org/location/</d:Scopes>"
                + "<d:XAddrs>http://192.168.1.50:8899/onvif/device_service</d:XAddrs>"
                + "</d:ProbeMatch></d:ProbeMatches></SOAP-ENV:Body></SOAP-ENV:Envelope>";
        NetworkScanner.OnvifInfo info = NetworkScanner.parseOnvif(xml);
        assertNotNull(info);
        assertEquals("Mini Spy Cam", info.name);
        assertEquals("HI3518E", info.hardware);
        assertNull(NetworkScanner.parseOnvif("<Envelope><Hello/></Envelope>"));
    }

    @Test
    public void parsesUpnpDescriptionAndHeaders() {
        String reply = "HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\n\r\n<root><device>"
                + "<friendlyName>Living room &amp; hall</friendlyName><manufacturer>Reolink</manufacturer>"
                + "<modelName>E1 Pro</modelName></device></root>";
        NetworkScanner.UpnpInfo info = NetworkScanner.parseUpnpDescription(reply);
        assertEquals("Living room & hall", info.name);
        assertEquals("Reolink", info.maker);
        assertEquals("E1 Pro", info.model);
        assertEquals("text/xml", NetworkScanner.header(reply, "content-type"));
        assertNull(NetworkScanner.header(reply, "server"));
    }

    @Test
    public void addressesAroundThePhone() throws IOException {
        Inet4Address self = (Inet4Address) InetAddress.getByName("192.168.1.37");
        List<InetAddress> hosts = NetworkScanner.hostsAround(self, 24);
        assertEquals(253, hosts.size()); // .1 to .254, minus the phone
        assertEquals("192.168.1.1", hosts.get(0).getHostAddress());
        assertFalse(hosts.contains(self));

        // A huge hotel network is narrowed to the 254 addresses around the phone.
        List<InetAddress> big = NetworkScanner.hostsAround((Inet4Address) InetAddress.getByName("10.20.30.40"), 16);
        assertEquals(253, big.size());
        assertEquals("10.20.30.1", big.get(0).getHostAddress());

        assertEquals(1, NetworkScanner.hostsAround((Inet4Address) InetAddress.getByName("10.0.0.1"), 30).size());
    }

    @Test
    public void jsonIsSafeToPasteIntoJavaScript() {
        assertEquals("\"a\\\"b\\\\c\\n\\u003cimg\\u003e\\u2028\"", NetworkScanner.jsonString("a\"b\\c\n<img> "));
        NetworkScanner.Device d = device("10.0.0.9");
        d.addPort(554);
        d.rtsp = true;
        NetworkScanner.classify(d);
        String json = d.toJson();
        assertTrue(json, json.startsWith("{\"ip\":\"10.0.0.9\",\"name\":null,\"verdict\":\"likely\""));
        assertTrue(json, json.contains("\"ports\":[554]"));
    }

    // ── A real scan against fake devices on this computer ─────────────────

    /** Accepts connections and answers each with `reply`. */
    private static ServerSocket fakeServer(String reply, boolean waitForRequest) throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(2000);
                    if (waitForRequest) {
                        InputStream in = s.getInputStream();
                        StringBuilder req = new StringBuilder();
                        int c;
                        while ((c = in.read()) != -1) {
                            req.append((char) c);
                            if (req.toString().endsWith("\r\n\r\n")) break;
                        }
                    }
                    OutputStream out = s.getOutputStream();
                    out.write(reply.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } catch (IOException ignored) {
                    // connection dropped or server closed
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return server;
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    @Test
    public void scansAFakeCamera() throws Exception {
        try (ServerSocket rtsp = fakeServer("RTSP/1.0 200 OK\r\nCSeq: 1\r\nServer: Rtsp Server/3.0\r\n"
                        + "Public: OPTIONS, DESCRIBE, SETUP, PLAY\r\n\r\n", true);
                ServerSocket http = fakeServer("HTTP/1.0 401 Unauthorized\r\nServer: GoAhead-Webs\r\n"
                        + "WWW-Authenticate: Basic realm=\"IPCamera Login\"\r\n\r\n<html><title>Login</title></html>",
                        true)) {
            int nothing = freePort();
            NetworkScanner.Config config = new NetworkScanner.Config();
            config.ports.put(rtsp.getLocalPort(), NetworkScanner.Role.RTSP);
            config.ports.put(http.getLocalPort(), NetworkScanner.Role.HTTP);
            config.ports.put(nothing, NetworkScanner.Role.TUYA);
            config.announcements = false;
            config.identifyMs = 6000;

            List<String> phases = Collections.synchronizedList(new ArrayList<>());
            List<List<NetworkScanner.Device>> finished = new ArrayList<>();
            NetworkScanner.Listener listener = new NetworkScanner.Listener() {
                @Override
                public void progress(double fraction, String phase) {
                    phases.add(phase);
                }

                @Override
                public void devices(List<NetworkScanner.Device> devices) {}

                @Override
                public void done(List<NetworkScanner.Device> devices, String error) {
                    assertNull(error);
                    finished.add(devices);
                }
            };
            List<InetAddress> hosts = Collections.singletonList(InetAddress.getLoopbackAddress());
            List<NetworkScanner.Device> result = new NetworkScanner(config).scan(hosts, listener, new AtomicBoolean());

            assertEquals(1, finished.size());
            assertEquals(1, result.size());
            NetworkScanner.Device cam = result.get(0);
            assertEquals("likely", cam.verdict());
            assertTrue(cam.openPorts().contains(rtsp.getLocalPort()));
            assertTrue(cam.openPorts().contains(http.getLocalPort()));
            assertFalse(cam.openPorts().contains(nothing));
            String evidence = String.join(" | ", cam.evidence());
            assertTrue(evidence, evidence.contains("Streams video"));
            assertTrue(evidence, evidence.contains("ipcamera") || evidence.contains("tiny web server"));
            assertTrue(cam.toJson(), cam.toJson().contains("\"web\":\"http://127.0.0.1:" + http.getLocalPort() + "/\""));
            assertTrue(phases.contains(NetworkScanner.PHASE_ASK));
        }
    }

    @Test
    public void stopsWhenCancelled() throws Exception {
        NetworkScanner.Config config = NetworkScanner.Config.defaults();
        config.announcements = false;
        AtomicBoolean cancelled = new AtomicBoolean(true);
        long start = System.currentTimeMillis();
        List<InetAddress> hosts = NetworkScanner.hostsAround((Inet4Address) InetAddress.getByName("10.255.255.10"), 24);
        new NetworkScanner(config).scan(hosts, new NetworkScanner.Listener() {
            @Override
            public void progress(double fraction, String phase) {}

            @Override
            public void devices(List<NetworkScanner.Device> devices) {}

            @Override
            public void done(List<NetworkScanner.Device> devices, String error) {}
        }, cancelled);
        assertTrue("cancelled scan should return quickly", System.currentTimeMillis() - start < 3000);
    }

    @Test
    public void hearsACameraAnnouncingItself() throws Exception {
        // Any up, multicast-capable interface with an IPv4 address will do.
        NetworkInterface lo = null;
        InetAddress self = null;
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!ni.isUp() || !ni.supportsMulticast()) continue;
            for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                if (a instanceof Inet4Address) {
                    lo = ni;
                    self = a;
                }
            }
            if (lo != null && !lo.isLoopback()) break;
        }
        Assume.assumeTrue("no multicast-capable interface", lo != null);
        InetAddress group = InetAddress.getByName("239.255.255.250");
        MulticastSocket camera;
        try {
            camera = new MulticastSocket(3702);
            camera.setNetworkInterface(lo);
            camera.joinGroup(new java.net.InetSocketAddress(group, 3702), lo);
        } catch (IOException e) {
            Assume.assumeNoException("multicast not available here", e);
            return;
        }
        String match = "<Envelope><Body><ProbeMatches><ProbeMatch><Types>dn:NetworkVideoTransmitter</Types>"
                + "<Scopes>onvif://www.onvif.org/name/Nursery_Cam onvif://www.onvif.org/hardware/C6N</Scopes>"
                + "</ProbeMatch></ProbeMatches></Body></Envelope>";
        Thread responder = new Thread(() -> {
            byte[] buf = new byte[8192];
            try {
                camera.setSoTimeout(5000);
                DatagramPacket probe = new DatagramPacket(buf, buf.length);
                camera.receive(probe);
                byte[] reply = match.getBytes(StandardCharsets.UTF_8);
                camera.send(new DatagramPacket(reply, reply.length, probe.getSocketAddress()));
            } catch (IOException ignored) {
                // no probe arrived
            }
        });
        responder.setDaemon(true);
        responder.start();
        try {
            NetworkScanner.Config config = new NetworkScanner.Config();
            config.iface = lo;
            config.listenMs = 1500;
            List<NetworkScanner.Device> result = new NetworkScanner(config).scan(
                    Collections.singletonList(self), new NetworkScanner.Listener() {
                        @Override
                        public void progress(double fraction, String phase) {}

                        @Override
                        public void devices(List<NetworkScanner.Device> devices) {}

                        @Override
                        public void done(List<NetworkScanner.Device> devices, String error) {}
                    }, new AtomicBoolean());
            Assume.assumeFalse("probe didn't reach the fake camera (no multicast here)", result.isEmpty());
            NetworkScanner.Device cam = result.get(0);
            assertEquals("likely", cam.verdict());
            assertEquals("Nursery Cam", cam.displayName());
        } finally {
            camera.close();
        }
    }
}
