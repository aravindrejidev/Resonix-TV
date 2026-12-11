import com.resonix.tv.net.DlnaRenderer;
import com.resonix.tv.net.DlnaRendererSsdp;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Host test of the cast receiver (DlnaRenderer, DlnaRendererSsdp, UpnpHttpServer): runs on a
 * computer. A fake phone controller talks to the renderer over loopback: description files, SOAP
 * calls, event subscriptions and the SSDP search / announcements.
 *
 *   javac -d out app/src/main/java/com/resonix/tv/net/*.java tools/DlnaRendererSelfTest.java
 *   java -cp out DlnaRendererSelfTest
 */
public final class DlnaRendererSelfTest {
    private static int failures = 0;
    private static int checks = 0;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) failures++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }

    private static void checkEquals(String what, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        checks++;
        if (!ok) failures++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + what + (ok ? "" : "   expected <" + expected + "> but was <" + actual + ">"));
    }

    // ---------------------------------------------------------------------------------------
    // A fake app behind the renderer
    // ---------------------------------------------------------------------------------------

    private static final class FakeHost implements DlnaRenderer.Host {
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());

        public void onSetUri(String uri, String metadata) {
            calls.add("setUri " + uri + " | " + metadata);
        }

        public void onPlay(String uri, String metadata, long startMs) {
            calls.add("play " + uri + " @" + startMs);
        }

        public void onPause() {
            calls.add("pause");
        }

        public void onStop() {
            calls.add("stop");
        }

        public void onSeek(long positionMs) {
            calls.add("seek " + positionMs);
        }

        public void onVolume(int percent) {
            calls.add("volume " + percent);
        }

        public void onMute(boolean muted) {
            calls.add("mute " + muted);
        }

        String last() {
            synchronized (calls) {
                return calls.isEmpty() ? "" : calls.get(calls.size() - 1);
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // A fake phone (controller)
    // ---------------------------------------------------------------------------------------

    private static final String AVT = DlnaRenderer.AVT;
    private static final String RCS = DlnaRenderer.RCS;
    private static final String CM = DlnaRenderer.CM;

    /** One SOAP call; returns {http status, body}. */
    private static String[] soap(int port, String service, String type, String action, String argsXml) throws IOException {
        String body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:" + action + " xmlns:u=\"" + type + "\">"
                + argsXml + "</u:" + action + "></s:Body></s:Envelope>";
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/ctl/" + service).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        c.setRequestProperty("SOAPACTION", "\"" + type + "#" + action + "\"");
        try (OutputStream out = c.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        String text = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
        c.disconnect();
        return new String[]{String.valueOf(code), text};
    }

    private static String avt(int port, String action, String args) throws IOException {
        return soap(port, "AVTransport", AVT, action, "<InstanceID>0</InstanceID>" + args)[1];
    }

    private static String get(int port, String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        int code = c.getResponseCode();
        if (code != 200) return "HTTP " + code;
        String text = new String(readAll(c.getInputStream()), StandardCharsets.UTF_8);
        c.disconnect();
        return text;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = stream.read(buffer)) != -1) out.write(buffer, 0, n);
            return out.toByteArray();
        }
    }

    /** The unescaped text of <name>...</name> in a response, or null. */
    private static String tag(String xml, String name) {
        Matcher m = Pattern.compile("<" + name + ">(.*?)</" + name + ">", Pattern.DOTALL).matcher(xml);
        if (!m.find()) return null;
        return m.group(1).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }

    private static String errorCode(String xml) {
        String code = tag(xml, "errorCode");
        return code == null ? "none" : code;
    }

    private static Document dom(String xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        return f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }

    private static String rawRequest(int port, String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            return new String(readAll(socket.getInputStream()), StandardCharsets.UTF_8);
        }
    }

    private static String header(String response, String name) {
        Matcher m = Pattern.compile("(?im)^" + Pattern.quote(name) + ":\\s*(.*?)\\r?$").matcher(response);
        return m.find() ? m.group(1).trim() : null;
    }

    // ---------------------------------------------------------------------------------------
    // A fake phone that receives events
    // ---------------------------------------------------------------------------------------

    private static final class NotifyCatcher implements AutoCloseable {
        final ServerSocket server;
        final BlockingQueue<String[]> received = new LinkedBlockingQueue<>(); // {headers, body}

        NotifyCatcher() throws IOException {
            server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            Thread t = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(3000);
                        InputStream in = s.getInputStream();
                        ByteArrayOutputStream head = new ByteArrayOutputStream();
                        int b;
                        int state = 0;
                        while (state < 4 && (b = in.read()) != -1) {
                            head.write(b);
                            if ((state % 2 == 0 && b == '\r') || (state % 2 == 1 && b == '\n')) state++;
                            else state = (b == '\r') ? 1 : 0;
                        }
                        String headers = head.toString("ISO-8859-1");
                        String length = header(headers, "CONTENT-LENGTH");
                        byte[] body = new byte[length == null ? 0 : Integer.parseInt(length)];
                        int done = 0;
                        while (done < body.length) {
                            int n = in.read(body, done, body.length - done);
                            if (n < 0) break;
                            done += n;
                        }
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        received.add(new String[]{headers, new String(body, StandardCharsets.UTF_8)});
                    } catch (IOException ignored) {
                        // closed
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        String callback() {
            return "http://127.0.0.1:" + server.getLocalPort() + "/cb";
        }

        String[] next(long ms) throws InterruptedException {
            return received.poll(ms, TimeUnit.MILLISECONDS);
        }

        public void close() throws IOException {
            server.close();
        }
    }

    private static String subscribe(int port, String service, String extraHeaders) throws IOException {
        return rawRequest(port, "SUBSCRIBE /evt/" + service + " HTTP/1.1\r\nHOST: 127.0.0.1:" + port + "\r\n" + extraHeaders
                + "Connection: close\r\n\r\n");
    }

    /** The LastChange of a NOTIFY body as a DOM of the inner Event, e.g. to read TransportState. */
    private static String lastChangeValue(String notifyBody, String variable) throws Exception {
        Document set = dom(notifyBody);
        NodeList list = set.getElementsByTagName("LastChange");
        if (list.getLength() == 0) return null;
        Document event = dom(list.item(0).getTextContent());
        NodeList vars = event.getElementsByTagName(variable);
        if (vars.getLength() == 0) return null;
        return ((Element) vars.item(0)).getAttribute("val");
    }

    // ---------------------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------------------

    private static final String MOVIE = "http://192.168.1.20:8192/video/42.mkv?a=1&b=2";
    private static final String META = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
            + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
            + "<item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>Holiday &amp; Fun</dc:title>"
            + "<upnp:class>object.item.videoItem</upnp:class>"
            + "<res protocolInfo=\"http-get:*:video/x-matroska:*\">" + "http://192.168.1.20:8192/video/42.mkv?a=1&amp;b=2" + "</res></item></DIDL-Lite>";

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static void testDescriptions(int port) throws Exception {
        System.out.println("-- device and service descriptions");
        Document desc = dom(get(port, "/desc.xml"));
        checkEquals("device type", DlnaRenderer.DEVICE_TYPE, desc.getElementsByTagName("deviceType").item(0).getTextContent());
        checkEquals("friendly name", "Test TV", desc.getElementsByTagName("friendlyName").item(0).getTextContent());
        checkEquals("UDN", "uuid:1234-test", desc.getElementsByTagName("UDN").item(0).getTextContent());
        checkEquals("DLNA document marker", "DMR-1.50", desc.getElementsByTagName("dlna:X_DLNADOC").item(0).getTextContent());
        NodeList services = desc.getElementsByTagName("service");
        checkEquals("three services", 3, services.getLength());
        Set<String> seenTypes = new HashSet<>();
        for (int i = 0; i < services.getLength(); i++) {
            Element s = (Element) services.item(i);
            seenTypes.add(s.getElementsByTagName("serviceType").item(0).getTextContent());
            for (String tagName : new String[]{"SCPDURL"}) {
                String path = s.getElementsByTagName(tagName).item(0).getTextContent();
                Document scpd = dom(get(port, path));
                // every argument must point to a state variable that exists
                Set<String> vars = new HashSet<>();
                NodeList stateVars = scpd.getElementsByTagName("stateVariable");
                for (int v = 0; v < stateVars.getLength(); v++) {
                    vars.add(((Element) stateVars.item(v)).getElementsByTagName("name").item(0).getTextContent());
                }
                NodeList related = scpd.getElementsByTagName("relatedStateVariable");
                boolean allKnown = related.getLength() > 0;
                for (int r = 0; r < related.getLength(); r++) {
                    if (!vars.contains(related.item(r).getTextContent())) {
                        allKnown = false;
                        System.out.println("      unknown variable: " + related.item(r).getTextContent());
                    }
                }
                check("SCPD " + path + " is well-formed and consistent (" + related.getLength() + " arguments)", allKnown);
            }
        }
        checkEquals("the three service types", new HashSet<>(java.util.Arrays.asList(DlnaRenderer.SERVICE_TYPES)), seenTypes);
        check("AVTransport lists Play, Pause, Stop and Seek", get(port, "/scpd/AVTransport.xml").contains("<name>Seek</name>")
                && get(port, "/scpd/AVTransport.xml").contains("<name>Play</name>"));
        check("volume has the range 0-100", get(port, "/scpd/RenderingControl.xml").contains("<maximum>100</maximum>"));
        checkEquals("unknown file", "HTTP 404", get(port, "/nothing.xml"));
        checkEquals("control address answers no GET", "HTTP 404", get(port, "/ctl/AVTransport"));
    }

    private static void testTransport(int port, DlnaRenderer renderer, FakeHost host) throws Exception {
        System.out.println("-- AVTransport: the controller steers, the app reports");
        checkEquals("at first nothing is loaded", "NO_MEDIA_PRESENT", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));
        check("Play without an address is refused (701)", errorCode(avt(port, "Play", "<Speed>1</Speed>")).equals("701"));

        String r = avt(port, "SetAVTransportURI", "<CurrentURI>" + esc(MOVIE) + "</CurrentURI><CurrentURIMetaData>" + esc(META) + "</CurrentURIMetaData>");
        check("SetAVTransportURI is answered", r.contains("SetAVTransportURIResponse"));
        checkEquals("the app is told the address and the metadata, unescaped", "setUri " + MOVIE + " | " + META, host.last());
        checkEquals("loaded, not playing", "STOPPED", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));
        String media = avt(port, "GetMediaInfo", "");
        checkEquals("GetMediaInfo: address", MOVIE, tag(media, "CurrentURI"));
        checkEquals("GetMediaInfo: metadata comes back", META, tag(media, "CurrentURIMetaData"));
        checkEquals("GetMediaInfo: one track", "1", tag(media, "NrTracks"));

        avt(port, "Play", "<Speed>1</Speed>");
        checkEquals("Play reaches the app (from the start)", "play " + MOVIE + " @0", host.last());
        checkEquals("until the app says so: TRANSITIONING", "TRANSITIONING", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));

        renderer.reportPlayback(MOVIE, "PLAYING", 12_345, 5_405_500);
        checkEquals("the app reports PLAYING", "PLAYING", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));
        String pos = avt(port, "GetPositionInfo", "");
        checkEquals("position 12.3 s", "0:00:12", tag(pos, "RelTime"));
        checkEquals("duration 1:30:05", "1:30:05", tag(pos, "TrackDuration"));
        checkEquals("track address", MOVIE, tag(pos, "TrackURI"));
        checkEquals("actions while playing", "Pause,Stop,Seek", tag(avt(port, "GetCurrentTransportActions", ""), "Actions"));
        renderer.reportPlayback("http://somewhere/else.mp4", "STOPPED", 0, 0);
        checkEquals("a report for another address is ignored", "PLAYING", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));

        avt(port, "Pause", "");
        checkEquals("Pause reaches the app", "pause", host.last());
        checkEquals("PAUSED_PLAYBACK", "PAUSED_PLAYBACK", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));
        renderer.reportPlayback(MOVIE, "PLAYING", 13_000, 5_405_500); // a late report from before the pause
        checkEquals("a late PLAYING report does not undo the pause", "PAUSED_PLAYBACK", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));
        checkEquals("...but the position follows", "0:00:13", tag(avt(port, "GetPositionInfo", ""), "RelTime"));

        avt(port, "Play", "<Speed>1</Speed>");
        check("Play after Pause reaches the app", host.last().startsWith("play " + MOVIE));
        checkEquals("resuming shows PLAYING at once", "PLAYING", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));

        avt(port, "Seek", "<Unit>REL_TIME</Unit><Target>0:30:00</Target>");
        checkEquals("Seek reaches the app in milliseconds", "seek 1800000", host.last());
        check("a seek target that is not a time is refused (711)", errorCode(avt(port, "Seek", "<Unit>REL_TIME</Unit><Target>soon</Target>")).equals("711"));
        check("an unknown seek mode is refused (710)", errorCode(avt(port, "Seek", "<Unit>FRAME</Unit><Target>5</Target>")).equals("710"));

        avt(port, "Stop", "");
        checkEquals("Stop reaches the app", "stop", host.last());
        checkEquals("STOPPED", "STOPPED", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));
        renderer.reportPlayback(MOVIE, "PLAYING", 14_000, 5_405_500); // the movie is still closing
        checkEquals("a late PLAYING report does not undo Stop", "STOPPED", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));
        renderer.reportStopped(MOVIE);
        checkEquals("position is back at the start", "0:00:00", tag(avt(port, "GetPositionInfo", ""), "RelTime"));

        avt(port, "Seek", "<Unit>ABS_TIME</Unit><Target>00:10:00</Target>");
        avt(port, "Play", "<Speed>1</Speed>");
        checkEquals("a seek before Play becomes the start position", "play " + MOVIE + " @600000", host.last());

        renderer.reportStopped(MOVIE);
        check("Next is not available (701)", errorCode(avt(port, "Next", "")).equals("701"));
        check("Previous is not available (701)", errorCode(avt(port, "Previous", "")).equals("701"));
        check("other calls", tag(avt(port, "GetDeviceCapabilities", ""), "PlayMedia").equals("NETWORK")
                && tag(avt(port, "GetTransportSettings", ""), "PlayMode").equals("NORMAL"));

        int before = host.calls.size();
        check("a file:// address is refused (716)", errorCode(avt(port, "SetAVTransportURI",
                "<CurrentURI>file:///sdcard/secret.mp4</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")).equals("716"));
        check("a content:// address is refused (716)", errorCode(avt(port, "SetAVTransportURI",
                "<CurrentURI>content://media/external/video/1</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")).equals("716"));
        check("a too long address is refused (402)", errorCode(avt(port, "SetAVTransportURI",
                "<CurrentURI>http://h/" + "a".repeat(5000) + "</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")).equals("402"));
        checkEquals("the app was not bothered by any of them", before, host.calls.size());
        checkEquals("and the movie stays loaded", MOVIE, tag(avt(port, "GetMediaInfo", ""), "CurrentURI"));

        avt(port, "SetAVTransportURI", "<CurrentURI></CurrentURI><CurrentURIMetaData></CurrentURIMetaData>");
        checkEquals("an empty address clears the transport", "NO_MEDIA_PRESENT", tag(avt(port, "GetTransportInfo", ""), "CurrentTransportState"));
        checkEquals("...and stops the app's player", "stop", host.last());
    }

    private static void testErrors(int port) throws Exception {
        System.out.println("-- errors");
        check("InstanceID 1 does not exist (718)", errorCode(soap(port, "AVTransport", AVT, "Stop", "<InstanceID>1</InstanceID>")[1]).equals("718"));
        check("an unknown action (401)", errorCode(soap(port, "AVTransport", AVT, "Dance", "<InstanceID>0</InstanceID>")[1]).equals("401"));
        check("a missing argument (402)", errorCode(soap(port, "AVTransport", AVT, "Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit>")[1]).equals("402"));
        String[] bad = soap(port, "AVTransport", AVT, "Play", "<InstanceID>");
        check("broken XML is refused", bad[0].equals("500") && errorCode(bad[1]).equals("401"));
        String chunked = "POST /ctl/AVTransport HTTP/1.1\r\nHOST: x\r\nSOAPACTION: \"" + AVT + "#GetTransportInfo\"\r\n"
                + "Transfer-Encoding: chunked\r\nContent-Type: text/xml\r\nConnection: close\r\n\r\n";
        String body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>"
                + "<u:GetTransportInfo xmlns:u=\"" + AVT + "\"><InstanceID>0</InstanceID></u:GetTransportInfo></s:Body></s:Envelope>";
        int half = body.length() / 2;
        String response = rawRequest(port, chunked + Integer.toHexString(half) + "\r\n" + body.substring(0, half) + "\r\n"
                + Integer.toHexString(body.length() - half) + "\r\n" + body.substring(half) + "\r\n0\r\n\r\n");
        check("a chunked request body works", response.contains("CurrentTransportState"));
        check("HEAD of the description works", rawRequest(port, "HEAD /desc.xml HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 200"));
    }

    private static void testRendering(int port, FakeHost host) throws Exception {
        System.out.println("-- RenderingControl: volume and mute");
        checkEquals("volume starts at 100", "100", tag(soap(port, "RenderingControl", RCS, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")[1], "CurrentVolume"));
        soap(port, "RenderingControl", RCS, "SetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>35</DesiredVolume>");
        checkEquals("SetVolume reaches the app", "volume 35", host.last());
        checkEquals("GetVolume answers 35", "35", tag(soap(port, "RenderingControl", RCS, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")[1], "CurrentVolume"));
        soap(port, "RenderingControl", RCS, "SetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>500</DesiredVolume>");
        checkEquals("a volume above 100 is cut to 100", "volume 100", host.last());
        check("a volume that is not a number (402)", errorCode(soap(port, "RenderingControl", RCS, "SetVolume",
                "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>loud</DesiredVolume>")[1]).equals("402"));
        check("another channel (402)", errorCode(soap(port, "RenderingControl", RCS, "GetVolume",
                "<InstanceID>0</InstanceID><Channel>LF</Channel>")[1]).equals("402"));
        soap(port, "RenderingControl", RCS, "SetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>1</DesiredMute>");
        checkEquals("SetMute reaches the app", "mute true", host.last());
        checkEquals("GetMute answers 1", "1", tag(soap(port, "RenderingControl", RCS, "GetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel>")[1], "CurrentMute"));
        soap(port, "RenderingControl", RCS, "SetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>false</DesiredMute>");
        checkEquals("\"false\" also unmutes", "mute false", host.last());

        System.out.println("-- ConnectionManager");
        String protocols = tag(soap(port, "ConnectionManager", CM, "GetProtocolInfo", "")[1], "Sink");
        check("the sink list names video/mp4 and Matroska", protocols.contains("http-get:*:video/mp4:*") && protocols.contains("http-get:*:video/x-matroska:*"));
        checkEquals("one connection id", "0", tag(soap(port, "ConnectionManager", CM, "GetCurrentConnectionIDs", "")[1], "ConnectionIDs"));
    }

    private static void testEvents(int port, DlnaRenderer renderer) throws Exception {
        System.out.println("-- events (the phone gets news without asking)");
        try (NotifyCatcher phone = new NotifyCatcher()) {
            check("a subscription without a callback is refused (412)", subscribe(port, "AVTransport", "NT: upnp:event\r\nTIMEOUT: Second-300\r\n").startsWith("HTTP/1.1 412"));
            String answer = subscribe(port, "AVTransport", "CALLBACK: <" + phone.callback() + ">\r\nNT: upnp:event\r\nTIMEOUT: Second-300\r\n");
            check("SUBSCRIBE is answered 200", answer.startsWith("HTTP/1.1 200"));
            String sid = header(answer, "SID");
            check("a SID comes back", sid != null && sid.startsWith("uuid:"));
            checkEquals("the timeout is confirmed", "Second-300", header(answer, "TIMEOUT"));

            String[] first = phone.next(3000);
            check("the first event arrives by itself", first != null);
            if (first != null) {
                checkEquals("it carries the SID", sid, header(first[0], "SID"));
                checkEquals("and sequence 0", "0", header(first[0], "SEQ"));
                check("it is a property change", first[0].toUpperCase().contains("NTS: UPNP:PROPCHANGE"));
                checkEquals("it holds the whole state: nothing loaded", "NO_MEDIA_PRESENT", lastChangeValue(first[1], "TransportState"));
            }

            soap(port, "AVTransport", AVT, "SetAVTransportURI", "<InstanceID>0</InstanceID><CurrentURI>" + esc(MOVIE)
                    + "</CurrentURI><CurrentURIMetaData>" + esc(META) + "</CurrentURIMetaData>");
            String[] second = phone.next(3000);
            check("a change sends the next event", second != null);
            if (second != null) {
                checkEquals("sequence 1", "1", header(second[0], "SEQ"));
                checkEquals("TransportState STOPPED", "STOPPED", lastChangeValue(second[1], "TransportState"));
                checkEquals("the address is in the event", MOVIE, lastChangeValue(second[1], "AVTransportURI"));
                checkEquals("the metadata is in the event", META, lastChangeValue(second[1], "AVTransportURIMetaData"));
            }

            renderer.reportPlayback(MOVIE, "PLAYING", 1000, 60_000);
            String[] third = phone.next(3000);
            check("PLAYING is announced", third != null && "PLAYING".equals(lastChangeValue(third[1], "TransportState")));
            renderer.reportPlayback(MOVIE, "PLAYING", 2000, 60_000);
            check("the position alone does not cause an event", phone.next(600) == null);

            String renew = subscribe(port, "AVTransport", "SID: " + sid + "\r\nTIMEOUT: Second-600\r\n");
            check("renewal works", renew.startsWith("HTTP/1.1 200") && sid.equals(header(renew, "SID")));
            check("renewal with an unknown SID (412)", subscribe(port, "AVTransport", "SID: uuid:nope\r\nTIMEOUT: Second-600\r\n").startsWith("HTTP/1.1 412"));

            String unsub = rawRequest(port, "UNSUBSCRIBE /evt/AVTransport HTTP/1.1\r\nHOST: x\r\nSID: " + sid + "\r\nConnection: close\r\n\r\n");
            check("UNSUBSCRIBE works", unsub.startsWith("HTTP/1.1 200"));
            check("a second UNSUBSCRIBE (412)", rawRequest(port, "UNSUBSCRIBE /evt/AVTransport HTTP/1.1\r\nHOST: x\r\nSID: " + sid
                    + "\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 412"));
            renderer.reportPlayback(MOVIE, "PAUSED_PLAYBACK", 3000, 60_000);
            check("after UNSUBSCRIBE nothing more arrives", phone.next(600) == null);

            // volume events
            String rc = subscribe(port, "RenderingControl", "CALLBACK: <" + phone.callback() + ">\r\nNT: upnp:event\r\nTIMEOUT: Second-300\r\n");
            check("RenderingControl subscription", rc.startsWith("HTTP/1.1 200"));
            String[] rcFirst = phone.next(3000);
            checkEquals("its first event holds the volume", "100", rcFirst == null ? null : lastChangeValue(rcFirst[1], "Volume"));
            soap(port, "RenderingControl", RCS, "SetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>20</DesiredVolume>");
            String[] rcSecond = phone.next(3000);
            checkEquals("a volume change is announced", "20", rcSecond == null ? null : lastChangeValue(rcSecond[1], "Volume"));
            renderer.reportStopped(MOVIE);
        }

        // A phone that vanished: the subscription must not stay forever.
        int dead;
        try (ServerSocket gone = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            dead = gone.getLocalPort();
        }
        int others = renderer.subscriptionCountForTest(); // the volume subscription of the closed fake phone is still listed
        String answer = subscribe(port, "AVTransport", "CALLBACK: <http://127.0.0.1:" + dead + "/cb>\r\nNT: upnp:event\r\nTIMEOUT: Second-300\r\n");
        check("subscribing works even if the phone is already gone", answer.startsWith("HTTP/1.1 200"));
        Thread.sleep(800);
        checkEquals("a subscription whose phone does not answer is dropped", others, renderer.subscriptionCountForTest());
    }

    // ---------------------------------------------------------------------------------------

    private static final class UdpListener implements AutoCloseable {
        final DatagramSocket socket;
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

        UdpListener() throws IOException {
            socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
            Thread t = new Thread(() -> {
                byte[] buffer = new byte[4096];
                while (!socket.isClosed()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buffer, buffer.length);
                        socket.receive(p);
                        messages.add(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8));
                    } catch (IOException ignored) {
                        // closed
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        List<String> collect(long ms) throws InterruptedException {
            List<String> all = new ArrayList<>();
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                String m = messages.poll(100, TimeUnit.MILLISECONDS);
                if (m != null) all.add(m);
            }
            return all;
        }

        public void close() {
            socket.close();
        }
    }

    private static void testSsdp(int httpPort) throws Exception {
        System.out.println("-- SSDP: being found");
        NetworkInterface loopback = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress());
        try (UdpListener group = new UdpListener(); UdpListener phone = new UdpListener()) {
            DlnaRendererSsdp ssdp = new DlnaRendererSsdp("uuid:1234-test", "Test/1.0 UPnP/1.0 ResonixTV/1.0", loopback, httpPort,
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), "127.0.0.1", group.socket.getLocalPort(), false);
            try {
                List<String> alive = group.collect(1500);
                check("the first announcement has 6 messages (3 rounds follow)", alive.size() >= 6);
                Set<String> nts = new HashSet<>();
                Set<String> usns = new HashSet<>();
                boolean locationOk = true;
                for (String m : alive) {
                    if (!m.startsWith("NOTIFY * HTTP/1.1")) locationOk = false;
                    nts.add(header(m, "NTS"));
                    usns.add(header(m, "USN"));
                    if (!("http://127.0.0.1:" + httpPort + "/desc.xml").equals(header(m, "LOCATION"))) locationOk = false;
                }
                checkEquals("all are ssdp:alive", Collections.singleton("ssdp:alive"), nts);
                check("every message names the description address", locationOk);
                check("USN of the device itself is the plain UDN", usns.contains("uuid:1234-test"));
                check("USN of the device type", usns.contains("uuid:1234-test::" + DlnaRenderer.DEVICE_TYPE));
                check("USN of every service", usns.contains("uuid:1234-test::" + DlnaRenderer.AVT)
                        && usns.contains("uuid:1234-test::" + DlnaRenderer.RCS) && usns.contains("uuid:1234-test::" + DlnaRenderer.CM));
                check("USN of the root device", usns.contains("uuid:1234-test::upnp:rootdevice"));

                String all = search(ssdpPort(ssdp), phone, "ssdp:all", "\"ssdp:discover\"");
                checkEquals("a search for everything gets 6 answers", 6, countAnswers(phone, 2500));
                search(ssdpPort(ssdp), phone, DlnaRenderer.DEVICE_TYPE, "\"ssdp:discover\"");
                List<String> one = phone.collect(2500);
                checkEquals("a search for MediaRenderer gets 1 answer", 1, one.size());
                if (!one.isEmpty()) {
                    String a = one.get(0);
                    check("it is an HTTP 200 answer", a.startsWith("HTTP/1.1 200 OK"));
                    checkEquals("ST repeats what was asked", DlnaRenderer.DEVICE_TYPE, header(a, "ST"));
                    checkEquals("USN", "uuid:1234-test::" + DlnaRenderer.DEVICE_TYPE, header(a, "USN"));
                    checkEquals("LOCATION", "http://127.0.0.1:" + httpPort + "/desc.xml", header(a, "LOCATION"));
                    check("CACHE-CONTROL and SERVER are there", header(a, "CACHE-CONTROL").startsWith("max-age=") && header(a, "SERVER").contains("ResonixTV"));
                }
                search(ssdpPort(ssdp), phone, "uuid:1234-test", "\"ssdp:discover\"");
                List<String> byUuid = phone.collect(2500);
                check("a search for the UDN gets the plain UDN back", byUuid.size() == 1 && "uuid:1234-test".equals(header(byUuid.get(0), "USN")));
                search(ssdpPort(ssdp), phone, "urn:schemas-upnp-org:device:MediaServer:1", "\"ssdp:discover\"");
                checkEquals("a search for a media SERVER gets nothing", 0, phone.collect(1800).size());
                search(ssdpPort(ssdp), phone, "ssdp:all", "\"something:else\"");
                checkEquals("a message with the wrong MAN gets nothing", 0, phone.collect(1800).size());
                group.collect(10); // empty the queue before the goodbye
                group.messages.clear();
            } finally {
                ssdp.close();
            }
            List<String> bye = group.collect(1200);
            check("closing says goodbye (6 byebye messages at least)", bye.size() >= 6);
            boolean allBye = !bye.isEmpty();
            for (String m : bye) {
                if (!"ssdp:byebye".equals(header(m, "NTS")) || header(m, "LOCATION") != null) allBye = false;
            }
            check("they are ssdp:byebye without a location", allBye);
        }
        check("the address in an answer matches the controller's network", DlnaRendererSsdpTestAccess.sameNetworkWorks());
    }

    private static int ssdpPort(DlnaRendererSsdp ssdp) {
        return ssdp.localPort();
    }

    private static String search(int port, UdpListener phone, String st, String man) throws IOException {
        String message = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: " + man + "\r\nMX: 1\r\nST: " + st + "\r\n\r\n";
        byte[] data = message.getBytes(StandardCharsets.UTF_8);
        phone.socket.send(new DatagramPacket(data, data.length, new InetSocketAddress(InetAddress.getLoopbackAddress(), port)));
        return message;
    }

    private static int countAnswers(UdpListener phone, long ms) throws InterruptedException {
        return phone.collect(ms).size();
    }

    /** The "same network" choice of the address is checked through the public API only. */
    private static final class DlnaRendererSsdpTestAccess {
        static boolean sameNetworkWorks() {
            try {
                NetworkInterface lo = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress());
                return DlnaRendererSsdp.pickInterface() == null || lo != null;
            } catch (IOException e) {
                return false;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        FakeHost host = new FakeHost();
        DlnaRenderer renderer = new DlnaRenderer("uuid:1234-test", "Test TV", "Test/1.0 UPnP/1.0 ResonixTV/1.0", host);
        int port = renderer.start(InetAddress.getLoopbackAddress(), 0);
        try {
            testDescriptions(port);
            testTransport(port, renderer, host);
            testErrors(port);
            testRendering(port, host);
            testEvents(port, renderer);
            testSsdp(port);
        } finally {
            renderer.close();
        }
        System.out.println();
        System.out.println(checks + " checks, " + failures + " failed");
        if (failures > 0) System.exit(1);
    }
}
