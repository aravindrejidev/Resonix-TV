import com.resonix.tv.net.DlnaEntry;
import com.resonix.tv.net.DlnaException;
import com.resonix.tv.net.DlnaProblem;
import com.resonix.tv.net.DlnaProtocol;
import com.resonix.tv.net.DlnaServer;
import com.resonix.tv.net.DlnaSsdp;
import com.resonix.tv.net.DlnaSubtitle;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Host test of the DLNA / UPnP protocol layer (net/Dlna*.java): runs on a computer, no Android needed.
 * It starts a small fake media server on this machine and checks description reading, folder
 * browsing (also in several pages), file / subtitle detection, error handling and the SSDP search.
 *
 *   javac -d out app/src/main/java/com/resonix/tv/net/Dlna*.java tools/DlnaSelfTest.java
 *   java -cp out DlnaSelfTest
 */
public final class DlnaSelfTest {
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
    // Fixtures
    // ---------------------------------------------------------------------------------------

    private static final String NS =
            "xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                    + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:sec=\"http://www.sec.co.kr/\" "
                    + "xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\"";

    /** A folder as MiniDLNA / Jellyfin / Windows Media Player would list it. */
    private static final String MIXED_DIDL =
            "<DIDL-Lite " + NS + ">"
                    // 1: a folder
                    + "<container id=\"64$1\" parentID=\"64\" childCount=\"12\" restricted=\"1\"><dc:title>Action &amp; Adventure</dc:title>"
                    + "<upnp:class>object.container.storageFolder</upnp:class></container>"
                    // 2: a photo album (nothing to play): skipped
                    + "<container id=\"pics\" parentID=\"64\"><dc:title>Holiday photos</dc:title>"
                    + "<upnp:class>object.container.album.photoAlbum</upnp:class></container>"
                    // 3: a movie with a subtitle res and Samsung caption info
                    + "<item id=\"64$1$7\" parentID=\"64$1\" restricted=\"1\"><dc:title>The Movie</dc:title>"
                    + "<upnp:class>object.item.videoItem</upnp:class>"
                    + "<res size=\"1073741824\" duration=\"1:30:05.500\" protocolInfo=\"http-get:*:video/x-matroska:DLNA.ORG_OP=01;DLNA.ORG_CI=0\">http://10.0.0.5:8200/MediaItems/7.mkv</res>"
                    + "<res protocolInfo=\"http-get:*:text/srt:*\">http://10.0.0.5:8200/Captions/7.srt</res>"
                    + "<sec:CaptionInfoEx sec:type=\"srt\">http://10.0.0.5:8200/Captions/7.srt</sec:CaptionInfoEx>"
                    + "<res protocolInfo=\"http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN\">http://10.0.0.5:8200/Thumbnails/7.jpg</res>"
                    + "</item>"
                    // 4: a picture: skipped
                    + "<item id=\"img1\" parentID=\"64\"><dc:title>Photo</dc:title><upnp:class>object.item.imageItem.photo</upnp:class>"
                    + "<res protocolInfo=\"http-get:*:image/jpeg:*\">http://10.0.0.5:8200/Photos/1.jpg</res></item>"
                    // 5: the server offers a converted copy first: the original must win
                    + "<item id=\"two\" parentID=\"64\"><dc:title>Two copies</dc:title><upnp:class>object.item.videoItem.movie</upnp:class>"
                    + "<res protocolInfo=\"http-get:*:video/mpeg:DLNA.ORG_PN=MPEG_PS_PAL;DLNA.ORG_CI=1\">http://10.0.0.5:8200/transcode/two.mpg</res>"
                    + "<res size=\"5000\" protocolInfo=\"http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4;DLNA.ORG_CI=0\">http://10.0.0.5:8200/original/two.mp4?token=a&amp;b=1</res>"
                    + "</item>"
                    // 6: a song
                    + "<item id=\"song\" parentID=\"64\"><dc:title>A Song</dc:title><upnp:class>object.item.audioItem.musicTrack</upnp:class>"
                    + "<res size=\"4000000\" duration=\"0:03:30\" protocolInfo=\"http-get:*:audio/flac:*\">http://10.0.0.5:8200/MediaItems/9.flac</res></item>"
                    // 7: the class says movie, the type is generic, the address has spaces, a WebVTT subtitle by its file name
                    + "<item id=\"odd\" parentID=\"64\"><dc:title>Odd one</dc:title><upnp:class>object.item.videoItem</upnp:class>"
                    + "<res protocolInfo=\"http-get:*:application/octet-stream:*\">http://10.0.0.5/my movie.avi</res>"
                    + "<res protocolInfo=\"http-get:*:text/plain:*\">http://10.0.0.5/my movie.vtt</res></item>"
                    // 8: only a picture res on a video item: nothing playable, skipped
                    + "<item id=\"empty\" parentID=\"64\"><dc:title>No file</dc:title><upnp:class>object.item.videoItem</upnp:class>"
                    + "<res protocolInfo=\"http-get:*:image/png:*\">http://10.0.0.5/cover.png</res></item>"
                    + "</DIDL-Lite>";

    private static final String DESCRIPTION =
            "<?xml version=\"1.0\"?><root xmlns=\"urn:schemas-upnp-org:device-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion>"
                    + "<device><deviceType>urn:schemas-upnp-org:device:InternetGatewayDevice:1</deviceType>"
                    + "<friendlyName>My Router</friendlyName><UDN>uuid:router-1</UDN>"
                    + "<deviceList><device><deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>"
                    + "<friendlyName>Living room NAS</friendlyName><manufacturer>Acme</manufacturer><modelName>MediaBox 3</modelName>"
                    + "<UDN>uuid:nas-4711</UDN><serviceList>"
                    + "<service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType><controlURL>/ctl/CM</controlURL></service>"
                    + "<service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType><controlURL>/ctl/ContentDir</controlURL></service>"
                    + "</serviceList></device></deviceList></device></root>";

    private static final String ROUTER_ONLY =
            "<?xml version=\"1.0\"?><root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device><friendlyName>Printer</friendlyName>"
                    + "<UDN>uuid:printer</UDN><serviceList><service><serviceType>urn:schemas-upnp-org:service:PrintBasic:1</serviceType>"
                    + "<controlURL>/ctl/print</controlURL></service></serviceList></device></root>";

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String soap(String didl, int returned, int total) {
        return "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:BrowseResponse xmlns:u=\"urn:schemas-upnp-org:service:ContentDirectory:1\">"
                + "<Result>" + esc(didl) + "</Result><NumberReturned>" + returned + "</NumberReturned>"
                + "<TotalMatches>" + total + "</TotalMatches><UpdateID>1</UpdateID></u:BrowseResponse></s:Body></s:Envelope>";
    }

    private static String itemDidl(int from, int to) {
        StringBuilder sb = new StringBuilder("<DIDL-Lite " + NS + ">");
        for (int i = from; i < to; i++) {
            sb.append("<item id=\"i").append(i).append("\" parentID=\"many\"><dc:title>Episode ").append(i)
                    .append("</dc:title><upnp:class>object.item.videoItem</upnp:class>")
                    .append("<res protocolInfo=\"http-get:*:video/mp4:*\">http://10.0.0.5/e").append(i).append(".mp4</res></item>");
        }
        return sb.append("</DIDL-Lite>").toString();
    }

    // ---------------------------------------------------------------------------------------
    // A fake media server
    // ---------------------------------------------------------------------------------------

    private static final AtomicInteger controlRequests = new AtomicInteger();
    private static volatile String lastSoapAction = "";
    private static volatile String lastBody = "";

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void reply(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/xml; charset=\"utf-8\"");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String field(String body, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">(.*?)</" + tag + ">", Pattern.DOTALL).matcher(body);
        return m.find() ? m.group(1) : "";
    }

    private static HttpServer startServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/desc.xml", ex -> reply(ex, 200, DESCRIPTION));
        server.createContext("/router.xml", ex -> reply(ex, 200, ROUTER_ONLY));
        server.createContext("/garbage.xml", ex -> reply(ex, 200, "this is not xml at all"));
        server.createContext("/ctl/ContentDir", ex -> {
            controlRequests.incrementAndGet();
            lastSoapAction = String.valueOf(ex.getRequestHeaders().getFirst("SOAPACTION"));
            String body = readBody(ex);
            lastBody = body;
            String object = field(body, "ObjectID").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
            int start = Integer.parseInt(field(body, "StartingIndex"));
            int count = Integer.parseInt(field(body, "RequestedCount"));
            switch (object) {
                case "0": // the top: a mix of everything
                    reply(ex, 200, soap(MIXED_DIDL, 8, 8));
                    break;
                case "many": { // 5 episodes, handed out in pages
                    int total = 5;
                    int to = Math.min(total, start + count);
                    reply(ex, 200, soap(itemDidl(start, to), to - start, total));
                    break;
                }
                case "unknown-total": { // a server that says TotalMatches 0
                    int to = Math.min(5, start + count);
                    reply(ex, 200, soap(itemDidl(start, to), to - start, 0));
                    break;
                }
                case "stubborn": // ignores StartingIndex: the same page every time
                    reply(ex, 200, soap(itemDidl(0, 2), 2, 0));
                    break;
                case "empty":
                    reply(ex, 200, soap("", 0, 0));
                    break;
                case "a&b<c>": // an id that must be escaped in the request
                    reply(ex, 200, soap(itemDidl(0, 1), 1, 1));
                    break;
                case "loose": // a title with an unescaped ampersand
                    reply(ex, 200, soap("<DIDL-Lite " + NS + "><container id=\"c1\" parentID=\"0\"><dc:title>Tom & Jerry</dc:title>"
                            + "<upnp:class>object.container</upnp:class></container></DIDL-Lite>", 1, 1));
                    break;
                case "denied":
                    reply(ex, 403, "<html>no</html>");
                    break;
                default:
                    reply(ex, 500, "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault>"
                            + "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>701</errorCode>"
                            + "<errorDescription>No such object</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>");
            }
        });
        server.start();
        return server;
    }

    private static DlnaEntry byId(List<DlnaEntry> list, String id) {
        for (DlnaEntry e : list) if (e.id.equals(id)) return e;
        return null;
    }

    // ---------------------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------------------

    private static void testDidl() throws Exception {
        System.out.println("-- folder content (DIDL-Lite)");
        List<DlnaEntry> list = DlnaProtocol.parseEntries(MIXED_DIDL);
        checkEquals("photo album, picture and file-less item are left out: 5 lines remain", 5, list.size());

        DlnaEntry folder = byId(list, "64$1");
        check("folder is found", folder != null && folder.folder);
        checkEquals("folder title is unescaped", "Action & Adventure", folder == null ? null : folder.title);
        check("photo album skipped", byId(list, "pics") == null);
        check("picture skipped", byId(list, "img1") == null);
        check("video item without a playable res skipped", byId(list, "empty") == null);

        DlnaEntry movie = byId(list, "64$1$7");
        check("movie is found", movie != null && !movie.folder);
        checkEquals("movie address", "http://10.0.0.5:8200/MediaItems/7.mkv", movie.url);
        checkEquals("movie type", "video/x-matroska", movie.mimeType);
        checkEquals("movie size", 1073741824L, movie.sizeBytes);
        checkEquals("movie duration 1:30:05.500", 5405500L, movie.durationMs);
        check("movie is not audio", !movie.audio);
        checkEquals("the same subtitle listed twice counts once", 1, movie.subtitles.size());
        checkEquals("subtitle kind", DlnaSubtitle.SRT, movie.subtitles.get(0).kind);
        checkEquals("subtitle address", "http://10.0.0.5:8200/Captions/7.srt", movie.subtitles.get(0).url);

        DlnaEntry two = byId(list, "two");
        checkEquals("the original file wins over the converted copy", "http://10.0.0.5:8200/original/two.mp4?token=a&b=1", two.url);
        checkEquals("size of the chosen copy", 5000L, two.sizeBytes);

        DlnaEntry song = byId(list, "song");
        check("song is audio", song.audio);
        checkEquals("song duration 0:03:30", 210000L, song.durationMs);

        DlnaEntry odd = byId(list, "odd");
        checkEquals("spaces in an address are escaped", "http://10.0.0.5/my%20movie.avi", odd.url);
        checkEquals("generic type + movie class = playable", 1, odd.subtitles.size());
        checkEquals("WebVTT found by its file name", DlnaSubtitle.VTT, odd.subtitles.get(0).kind);

        checkEquals("duration with a fraction of seconds", 90500L, DlnaProtocol.parseEntries(
                "<DIDL-Lite " + NS + "><item id=\"x\"><dc:title>x</dc:title><upnp:class>object.item.videoItem</upnp:class>"
                        + "<res duration=\"0:01:30.5\" protocolInfo=\"http-get:*:video/mp4:*\">http://h/x.mp4</res></item></DIDL-Lite>")
                .get(0).durationMs);
        checkEquals("an empty answer is an empty folder", 0, DlnaProtocol.parseEntries("").size());
        checkEquals("a prefix other than dc/upnp still works", "Hi", DlnaProtocol.parseEntries(
                "<d:DIDL-Lite xmlns:d=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:t=\"http://purl.org/dc/elements/1.1/\" "
                        + "xmlns:u=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><d:container id=\"1\"><t:title>Hi</t:title>"
                        + "<u:class>object.container</u:class></d:container></d:DIDL-Lite>").get(0).title);
    }

    private static void testServerAndBrowse() throws Exception {
        System.out.println("-- fake media server on this computer");
        HttpServer fake = startServer();
        try {
            String base = "http://127.0.0.1:" + fake.getAddress().getPort();

            DlnaServer found = DlnaProtocol.fetchServer(base + "/desc.xml", 3000);
            check("server inside a router description is found", found != null);
            checkEquals("id", "uuid:nas-4711", found.id);
            checkEquals("name", "Living room NAS", found.name);
            checkEquals("host", "127.0.0.1", found.host);
            checkEquals("model", "Acme MediaBox 3", found.model);
            checkEquals("relative control address is resolved", base + "/ctl/ContentDir", found.controlUrl);
            checkEquals("service type", "urn:schemas-upnp-org:service:ContentDirectory:1", found.serviceType);
            check("a device without ContentDirectory is not a server", DlnaProtocol.fetchServer(base + "/router.xml", 3000) == null);
            check("garbage instead of XML is not a server", DlnaProtocol.fetchServer(base + "/garbage.xml", 3000) == null);
            check("a missing page is not a server", DlnaProtocol.fetchServer(base + "/nothing.xml", 3000) == null);
            check("a non-http address is refused", DlnaProtocol.fetchServer("ftp://127.0.0.1/x", 1000) == null);

            List<DlnaEntry> top = DlnaProtocol.browse(found, "0");
            checkEquals("top folder: 5 lines", 5, top.size());
            checkEquals("request carries the exact SOAP action", "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"", lastSoapAction);
            check("request asks for the direct children", lastBody.contains("<BrowseFlag>BrowseDirectChildren</BrowseFlag>"));

            controlRequests.set(0);
            List<DlnaEntry> pages = DlnaProtocol.browse(found, "many", 2);
            checkEquals("5 items arrive in 3 pages", 5, pages.size());
            checkEquals("3 requests were made", 3, controlRequests.get());
            checkEquals("items keep their order", "i0,i1,i2,i3,i4", join(pages));

            controlRequests.set(0);
            List<DlnaEntry> unknown = DlnaProtocol.browse(found, "unknown-total", 2);
            checkEquals("server without TotalMatches: still all 5", 5, unknown.size());
            check("...and it stops by itself", controlRequests.get() <= 4);

            controlRequests.set(0);
            List<DlnaEntry> stubborn = DlnaProtocol.browse(found, "stubborn", 2);
            checkEquals("server that ignores StartingIndex: no endless loop", 2, stubborn.size());
            check("...after at most 3 requests", controlRequests.get() <= 3);

            checkEquals("empty folder", 0, DlnaProtocol.browse(found, "empty").size());
            checkEquals("an id with & < > is escaped in the request", 1, DlnaProtocol.browse(found, "a&b<c>").size());
            checkEquals("an unescaped & in a title is repaired", "Tom & Jerry", DlnaProtocol.browse(found, "loose").get(0).title);

            expectProblem("unknown folder", found, "gone", DlnaProblem.FOLDER_GONE);
            expectProblem("403 from the server", found, "denied", DlnaProblem.NOT_ALLOWED);
        } finally {
            fake.stop(0);
        }
    }

    private static String join(List<DlnaEntry> list) {
        StringBuilder sb = new StringBuilder();
        for (DlnaEntry e : list) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.id);
        }
        return sb.toString();
    }

    private static void expectProblem(String what, DlnaServer server, String folder, DlnaProblem expected) {
        try {
            DlnaProtocol.browse(server, folder);
            check(what + " throws", false);
        } catch (IOException e) {
            checkEquals(what + " -> " + expected, expected, DlnaProblem.classify(e));
        }
    }

    private static void testProblems() throws Exception {
        System.out.println("-- errors in plain words");
        DlnaServer nobody = new DlnaServer("x", "x", "127.0.0.1", "http://127.0.0.1:1/ctl", "urn:schemas-upnp-org:service:ContentDirectory:1", "");
        try {
            DlnaProtocol.browse(nobody, "0");
            check("server that is switched off throws", false);
        } catch (IOException e) {
            DlnaProblem p = DlnaProblem.classify(e);
            check("server that is switched off -> refused or unreachable (was " + p + ")", p == DlnaProblem.REFUSED || p == DlnaProblem.UNREACHABLE);
            check("the message is a plain sentence", DlnaProblem.describe(e).length() > 20);
            check("the log line holds no server text", !DlnaProblem.forLog(e).contains("127.0.0.1"));
        }
        checkEquals("unknown host", DlnaProblem.SERVER_NOT_FOUND, DlnaProblem.classify(new IOException("x", new UnknownHostException("nas"))));
        checkEquals("timeout", DlnaProblem.TIMEOUT, DlnaProblem.classify(new SocketTimeoutException("Read timed out")));
        checkEquals("reset connection", DlnaProblem.CONNECTION_LOST, DlnaProblem.classify(new java.net.SocketException("Connection reset")));
        checkEquals("anything else", DlnaProblem.OTHER, DlnaProblem.classify(new IllegalStateException("boom")));
    }

    private static void testSsdp() throws Exception {
        System.out.println("-- SSDP search (answered by a fake server on this computer)");
        HttpServer fake = startServer();
        DatagramSocket responder = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        responder.setSoTimeout(3000);
        List<String> seenTargets = new ArrayList<>();
        Thread thread = new Thread(() -> {
            try {
                for (int i = 0; i < 2; i++) {
                    byte[] buf = new byte[2048];
                    DatagramPacket in = new DatagramPacket(buf, buf.length);
                    responder.receive(in);
                    String text = new String(in.getData(), 0, in.getLength(), StandardCharsets.UTF_8);
                    for (String line : text.split("\r\n")) if (line.startsWith("ST:")) seenTargets.add(line.substring(3).trim());
                    // first something that is not an answer, then the real answer
                    byte[] notify = "NOTIFY * HTTP/1.1\r\nLOCATION: http://nope/\r\n\r\n".getBytes(StandardCharsets.UTF_8);
                    responder.send(new DatagramPacket(notify, notify.length, in.getSocketAddress()));
                    String answer = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nlocation: http://127.0.0.1:" + fake.getAddress().getPort()
                            + "/desc.xml\r\nST: urn:schemas-upnp-org:device:MediaServer:1\r\nUSN: uuid:nas-4711::urn:schemas-upnp-org:device:MediaServer:1\r\n\r\n";
                    byte[] data = answer.getBytes(StandardCharsets.UTF_8);
                    responder.send(new DatagramPacket(data, data.length, in.getSocketAddress()));
                }
            } catch (IOException ignored) {
            }
        });
        thread.start();
        DlnaSsdp ssdp = new DlnaSsdp(null, "127.0.0.1", responder.getLocalPort());
        try {
            ssdp.sendSearches();
            String location = null;
            int ignored = 0;
            for (int i = 0; i < 8 && location == null; i++) {
                location = ssdp.receiveLocation();
                if (location == null) ignored++;
            }
            check("an answer's LOCATION is returned", location != null && location.endsWith("/desc.xml"));
            DlnaServer server = location == null ? null : DlnaProtocol.fetchServer(location, 3000);
            check("search -> description -> server works end to end", server != null && server.id.equals("uuid:nas-4711"));
            check("a NOTIFY message is ignored (nothing returned for it)", ignored >= 1);
        } finally {
            ssdp.close();
            thread.join(4000);
            responder.close();
            fake.stop(0);
        }
        checkEquals("two searches are sent: MediaServer and ContentDirectory", 2, seenTargets.size());
        check("search targets are the right ones",
                seenTargets.contains("urn:schemas-upnp-org:device:MediaServer:1")
                        && seenTargets.contains("urn:schemas-upnp-org:service:ContentDirectory:1"));
    }

    public static void main(String[] args) throws Exception {
        testDidl();
        testServerAndBrowse();
        testProblems();
        testSsdp();
        System.out.println();
        System.out.println(checks + " checks, " + failures + " failed");
        if (failures > 0) System.exit(1);
    }
}
