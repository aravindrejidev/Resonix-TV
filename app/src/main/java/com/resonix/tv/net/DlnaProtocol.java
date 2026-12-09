package com.resonix.tv.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * The DLNA / UPnP media-server protocol: read a server's description, ask it for the content of a
 * folder (SOAP "Browse") and turn its answer (DIDL-Lite XML) into {@link DlnaEntry} lines.
 *
 * Plain Java with no Android classes, so the same code runs in tools/DlnaSelfTest.java on a computer.
 * Every method blocks: call it from a background thread. Failures leave as {@link DlnaException}.
 */
public final class DlnaProtocol {
    private DlnaProtocol() {
    }

    static final int CONNECT_TIMEOUT_MS = 6000;
    /** A NAS may have to wake its disks before it answers, so this is generous. */
    static final int READ_TIMEOUT_MS = 20000;
    /** How many lines one Browse request asks for. */
    public static final int PAGE_SIZE = 200;
    /** More than this in one folder is cut off (a safety net against a server that never stops). */
    static final int MAX_ENTRIES = 20000;
    private static final int MAX_BYTES = 12 * 1024 * 1024;
    static final String USER_AGENT = "Android UPnP/1.0 ResonixTV";

    // ------------------------------------------------------------------------------------------
    // Browse
    // ------------------------------------------------------------------------------------------

    /** Everything inside the folder [objectId] ("0" = the top), folders and playable files only. */
    public static List<DlnaEntry> browse(DlnaServer server, String objectId) throws IOException {
        return browse(server, objectId, PAGE_SIZE);
    }

    public static List<DlnaEntry> browse(DlnaServer server, String objectId, int pageSize) throws IOException {
        List<DlnaEntry> all = new ArrayList<>();
        int start = 0;
        String previousFirstId = null;
        while (all.size() < MAX_ENTRIES) {
            Page page = parsePage(soapBrowse(server, objectId, start, pageSize));
            if (page.numberReturned <= 0) break;
            // A server that ignores StartingIndex would send the same page again and again.
            if (page.firstId != null && page.firstId.equals(previousFirstId)) break;
            previousFirstId = page.firstId;
            all.addAll(page.entries);
            start += page.numberReturned;
            if (page.totalMatches > 0 && start >= page.totalMatches) break;
            if (page.totalMatches <= 0 && page.numberReturned < pageSize) break;
        }
        return all;
    }

    static String browseBody(String serviceType, String objectId, int start, int count) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:Browse xmlns:u=\"" + xmlEscape(serviceType) + "\">"
                + "<ObjectID>" + xmlEscape(objectId) + "</ObjectID>"
                + "<BrowseFlag>BrowseDirectChildren</BrowseFlag>"
                + "<Filter>*</Filter>"
                + "<StartingIndex>" + start + "</StartingIndex>"
                + "<RequestedCount>" + count + "</RequestedCount>"
                + "<SortCriteria></SortCriteria>"
                + "</u:Browse></s:Body></s:Envelope>";
    }

    private static String soapBrowse(DlnaServer server, String objectId, int start, int count) throws IOException {
        byte[] body = browseBody(server.serviceType, objectId, start, count).getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = null;
        try {
            connection = open(server.controlUrl, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            connection.setRequestProperty("SOAPACTION", "\"" + server.serviceType + "#Browse\"");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            int code = connection.getResponseCode();
            boolean ok = code >= 200 && code < 300;
            InputStream stream = ok ? connection.getInputStream() : connection.getErrorStream();
            String text = stream == null ? "" : readText(stream);
            if (!ok) throw errorFor(code, text);
            return text;
        } catch (DlnaException e) {
            throw e;
        } catch (IOException e) {
            throw new DlnaException(DlnaProblem.classify(e), e);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static final Pattern UPNP_ERROR_CODE = Pattern.compile("errorCode>\\s*(\\d{1,6})\\s*<");

    static DlnaException errorFor(int httpCode, String body) {
        Matcher matcher = UPNP_ERROR_CODE.matcher(body);
        if (matcher.find()) {
            int upnp = Integer.parseInt(matcher.group(1));
            // 701 = no such object, 710 = no such container
            if (upnp == 701 || upnp == 710) return new DlnaException(DlnaProblem.FOLDER_GONE);
        }
        if (httpCode == 401 || httpCode == 403) return new DlnaException(DlnaProblem.NOT_ALLOWED);
        return new DlnaException(DlnaProblem.BAD_ANSWER);
    }

    // ------------------------------------------------------------------------------------------
    // Browse answer -> entries
    // ------------------------------------------------------------------------------------------

    static final class Page {
        final List<DlnaEntry> entries;
        final int numberReturned;
        final int totalMatches;
        final String firstId;

        Page(List<DlnaEntry> entries, int numberReturned, int totalMatches, String firstId) {
            this.entries = entries;
            this.numberReturned = numberReturned;
            this.totalMatches = totalMatches;
            this.firstId = firstId;
        }
    }

    private static final class ParsedDidl {
        final List<DlnaEntry> entries;
        final int rawCount;
        final String firstId;

        ParsedDidl(List<DlnaEntry> entries, int rawCount, String firstId) {
            this.entries = entries;
            this.rawCount = rawCount;
            this.firstId = firstId;
        }
    }

    /** The SOAP answer of one Browse request. */
    static Page parsePage(String soapXml) throws DlnaException {
        Document document = parseXml(soapXml);
        Element root = document.getDocumentElement();
        Element result = findFirst(root, "Result");
        if (result == null) throw new DlnaException(DlnaProblem.BAD_ANSWER);
        ParsedDidl parsed = parseDidl(result.getTextContent());
        int returned = toInt(text(findFirst(root, "NumberReturned")), -1);
        int total = toInt(text(findFirst(root, "TotalMatches")), 0);
        if (returned < 0) returned = parsed.rawCount;
        return new Page(parsed.entries, returned, total, parsed.firstId);
    }

    /** The folders and playable files of a DIDL-Lite document. */
    public static List<DlnaEntry> parseEntries(String didl) throws DlnaException {
        return parseDidl(didl).entries;
    }

    private static final Pattern LOOSE_AMPERSAND =
            Pattern.compile("&(?!(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);)");

    private static ParsedDidl parseDidl(String didl) throws DlnaException {
        String text = didl == null ? "" : didl.trim();
        if (text.startsWith("\uFEFF")) text = text.substring(1).trim();
        if (text.isEmpty()) return new ParsedDidl(Collections.<DlnaEntry>emptyList(), 0, null);
        Document document;
        try {
            document = parseXml(text);
        } catch (DlnaException first) {
            // Some servers forget to escape an "&" in a title: try once more with that repaired.
            document = parseXml(LOOSE_AMPERSAND.matcher(text).replaceAll("&amp;"));
        }
        List<DlnaEntry> entries = new ArrayList<>();
        int rawCount = 0;
        String firstId = null;
        for (Element element : children(document.getDocumentElement())) {
            String name = localName(element);
            boolean folder = name.equals("container");
            if (!folder && !name.equals("item")) continue;
            rawCount++;
            String id = attr(element, "id");
            if (firstId == null && id != null && !id.isEmpty()) firstId = id;
            DlnaEntry entry = folder ? parseContainer(element) : parseItem(element);
            if (entry != null) entries.add(entry);
        }
        return new ParsedDidl(entries, rawCount, firstId);
    }

    private static DlnaEntry parseContainer(Element element) {
        String id = attr(element, "id");
        if (id == null || id.isEmpty()) return null;
        String title = null;
        String itemClass = "";
        for (Element child : children(element)) {
            String name = localName(child);
            if (title == null && name.equals("title")) title = text(child);
            else if (name.equals("class")) itemClass = text(child);
        }
        // Photo albums hold pictures only: nothing to play there.
        if (itemClass.toLowerCase(Locale.ROOT).startsWith("object.container.album.photoalbum")) return null;
        return new DlnaEntry(id, nonBlank(title, id), true, "", "", 0L, 0L, false, null);
    }

    private static final class Res {
        String url = "";
        String mime = "";
        boolean converted;
        long sizeBytes;
        long durationMs;
    }

    private static DlnaEntry parseItem(Element element) {
        String id = attr(element, "id");
        if (id == null || id.isEmpty()) return null;
        String title = null;
        String itemClass = "";
        List<Res> resources = new ArrayList<>();
        List<DlnaSubtitle> subtitles = new ArrayList<>();

        for (Element child : children(element)) {
            String name = localName(child);
            switch (name) {
                case "title":
                    if (title == null) title = text(child);
                    break;
                case "class":
                    itemClass = text(child);
                    break;
                case "res": {
                    Res res = new Res();
                    res.url = cleanUrl(text(child));
                    String protocolInfo = nonBlank(attr(child, "protocolInfo"), "");
                    res.mime = mimeOf(protocolInfo);
                    res.converted = protocolInfo.toUpperCase(Locale.ROOT).contains("DLNA.ORG_CI=1");
                    res.sizeBytes = toLong(attr(child, "size"));
                    res.durationMs = parseDuration(attr(child, "duration"));
                    if (isHttp(res.url)) resources.add(res);
                    break;
                }
                case "CaptionInfoEx":
                case "CaptionInfo":
                    addSubtitle(subtitles, cleanUrl(text(child)), kindOfType(attr(child, "type")));
                    break;
                case "subtitleFileUri":
                    addSubtitle(subtitles, cleanUrl(text(child)), kindOfType(attr(child, "subtitleFileType")));
                    break;
                default:
                    break;
            }
        }

        String classLower = itemClass.toLowerCase(Locale.ROOT);
        if (classLower.startsWith("object.item.imageitem")) return null;
        boolean typed = classLower.startsWith("object.item.videoitem") || classLower.startsWith("object.item.audioitem");

        // Sort the <res> lines into the movie itself and subtitle files.
        List<Res> media = new ArrayList<>();
        for (Res res : resources) {
            String mime = res.mime;
            if (mime.startsWith("image/")) continue;
            if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                media.add(res);
                continue;
            }
            String kind = subtitleKind(mime, res.url);
            if (kind != null) {
                addSubtitle(subtitles, res.url, kind);
            } else if (typed && !mime.startsWith("text/")) {
                media.add(res); // application/ogg, application/octet-stream ...: the item says it is a movie or a song
            }
        }
        // The original file wins over a copy the server converts on the fly (DLNA.ORG_CI=1).
        Res chosen = null;
        for (Res res : media) {
            if (!res.converted) {
                chosen = res;
                break;
            }
        }
        if (chosen == null && !media.isEmpty()) chosen = media.get(0);
        if (chosen == null) return null;

        boolean audio = classLower.startsWith("object.item.audioitem") || chosen.mime.startsWith("audio/");
        return new DlnaEntry(
                id, nonBlank(title, id), false, chosen.url, chosen.mime,
                chosen.sizeBytes, chosen.durationMs, audio, subtitles);
    }

    private static void addSubtitle(List<DlnaSubtitle> list, String url, String kind) {
        if (!isHttp(url)) return;
        String resolved = kind != null ? kind : kindOfExtension(url);
        if (resolved == null) return;
        for (DlnaSubtitle existing : list) {
            if (existing.url.equals(url)) return;
        }
        list.add(new DlnaSubtitle(url, resolved, list.isEmpty() ? "Subtitles" : "Subtitles " + (list.size() + 1)));
    }

    /** "http-get:*:video/mp4:DLNA.ORG_PN=AVC" -> "video/mp4". */
    static String mimeOf(String protocolInfo) {
        String[] parts = protocolInfo.split(":", 4);
        if (parts.length < 3) return "";
        String mime = parts[2].trim().toLowerCase(Locale.ROOT);
        int semicolon = mime.indexOf(';');
        if (semicolon >= 0) mime = mime.substring(0, semicolon).trim();
        return mime.equals("*") ? "" : mime;
    }

    private static String subtitleKind(String mime, String url) {
        if (mime.contains("subrip") || mime.endsWith("/srt") || mime.endsWith("/x-srt")) return DlnaSubtitle.SRT;
        if (mime.contains("vtt")) return DlnaSubtitle.VTT;
        if (mime.endsWith("/ssa") || mime.endsWith("/x-ssa") || mime.endsWith("/ass") || mime.endsWith("/x-ass")
                || mime.contains("substation")) {
            return DlnaSubtitle.SSA;
        }
        // A generic type ("text/plain", "application/octet-stream"): the file name decides.
        return kindOfExtension(url);
    }

    private static String kindOfType(String type) {
        if (type == null) return null;
        String t = type.trim().toLowerCase(Locale.ROOT);
        if (t.equals("srt") || t.equals("subrip")) return DlnaSubtitle.SRT;
        if (t.equals("vtt") || t.equals("webvtt")) return DlnaSubtitle.VTT;
        if (t.equals("ssa") || t.equals("ass")) return DlnaSubtitle.SSA;
        return null;
    }

    private static String kindOfExtension(String url) {
        return kindOfType(extensionOf(url));
    }

    /** The extension of the file name in an address, without query: ".../17.mkv?x=1" -> "mkv". */
    static String extensionOf(String url) {
        int query = url.indexOf('?');
        String path = query >= 0 ? url.substring(0, query) : url;
        String name = path.substring(path.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    /** "0:01:30.500" -> 90500. Anything unreadable -> 0. */
    static long parseDuration(String value) {
        if (value == null) return 0L;
        try {
            String[] parts = value.trim().split(":");
            if (parts.length != 3) return 0L;
            long hours = Long.parseLong(parts[0].trim());
            long minutes = Long.parseLong(parts[1].trim());
            String secondsText = parts[2].trim();
            int slash = secondsText.indexOf('/');
            if (slash >= 0) secondsText = secondsText.substring(0, slash);
            double seconds = Double.parseDouble(secondsText);
            long ms = hours * 3_600_000L + minutes * 60_000L + Math.round(seconds * 1000.0);
            return Math.max(ms, 0L);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------------------------------
    // Device description
    // ------------------------------------------------------------------------------------------

    /**
     * Reads the description a server announced in its SSDP answer. Null when the address does not
     * answer or the device has no ContentDirectory (a router, a printer ...).
     */
    public static DlnaServer fetchServer(String locationUrl, int timeoutMs) {
        if (!isHttp(locationUrl)) return null;
        String xml = httpGet(locationUrl, timeoutMs);
        if (xml == null) return null;
        try {
            return parseDescription(xml, locationUrl);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The MediaServer inside a device description (it may sit inside a bigger device), or null. */
    public static DlnaServer parseDescription(String xml, String locationUrl) throws DlnaException {
        Element root = parseXml(xml).getDocumentElement();
        String base = locationUrl;
        String urlBase = text(child(root, "URLBase"));
        if (!urlBase.isEmpty()) base = urlBase;
        Element device = child(root, "device");
        if (device == null) return null;
        return serverOf(device, base, locationUrl);
    }

    private static DlnaServer serverOf(Element device, String base, String location) {
        Element serviceList = child(device, "serviceList");
        if (serviceList != null) {
            for (Element service : children(serviceList)) {
                if (!localName(service).equals("service")) continue;
                String type = text(child(service, "serviceType"));
                String control = text(child(service, "controlURL"));
                if (control.isEmpty() || !type.toLowerCase(Locale.ROOT).contains("contentdirectory")) continue;
                String controlUrl = resolve(base, control);
                if (controlUrl == null) continue;
                String host = hostOf(location);
                String id = nonBlank(text(child(device, "UDN")), location);
                String name = nonBlank(text(child(device, "friendlyName")), host);
                String model = (text(child(device, "manufacturer")) + " " + text(child(device, "modelName"))).trim();
                return new DlnaServer(id, name, host, controlUrl, type, model);
            }
        }
        Element deviceList = child(device, "deviceList");
        if (deviceList != null) {
            for (Element inner : children(deviceList)) {
                if (!localName(inner).equals("device")) continue;
                DlnaServer found = serverOf(inner, base, location);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String resolve(String base, String relative) {
        try {
            return new URL(new URL(base), relative).toString();
        } catch (MalformedURLException e) {
            return null;
        }
    }

    private static String hostOf(String url) {
        try {
            String host = new URL(url).getHost();
            return host == null ? "" : host;
        } catch (MalformedURLException e) {
            return "";
        }
    }

    // ------------------------------------------------------------------------------------------
    // HTTP and XML helpers
    // ------------------------------------------------------------------------------------------

    /** The text at an address, or null when it does not answer with 200. */
    public static String httpGet(String url, int timeoutMs) {
        HttpURLConnection connection = null;
        try {
            connection = open(url, timeoutMs, timeoutMs);
            if (connection.getResponseCode() != 200) return null;
            return readText(connection.getInputStream());
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static HttpURLConnection open(String url, int connectMs, int readMs) throws IOException {
        URLConnection raw = new URL(url).openConnection();
        if (!(raw instanceof HttpURLConnection)) throw new DlnaException(DlnaProblem.BAD_ANSWER);
        HttpURLConnection connection = (HttpURLConnection) raw;
        connection.setConnectTimeout(connectMs);
        connection.setReadTimeout(readMs);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        return connection;
    }

    private static String readText(InputStream source) throws IOException {
        try (InputStream stream = source) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = stream.read(buffer)) != -1) {
                if (out.size() + n > MAX_BYTES) throw new DlnaException(DlnaProblem.BAD_ANSWER);
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static final ErrorHandler QUIET = new ErrorHandler() {
        @Override
        public void warning(SAXParseException e) {
        }

        @Override
        public void error(SAXParseException e) throws SAXException {
            throw e;
        }

        @Override
        public void fatalError(SAXParseException e) throws SAXException {
            throw e;
        }
    };

    static Document parseXml(String xml) throws DlnaException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            // The XML comes from a device on the network: no external documents, no entity tricks.
            // (A feature this XML parser does not know is skipped.)
            trySetFeature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
            trySetFeature(factory, "http://xml.org/sax/features/external-general-entities", false);
            trySetFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(QUIET);
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (SAXException | IOException | ParserConfigurationException | RuntimeException e) {
            throw new DlnaException(DlnaProblem.BAD_ANSWER, e);
        }
    }

    private static void trySetFeature(DocumentBuilderFactory factory, String feature, boolean value) {
        try {
            factory.setFeature(feature, value);
        } catch (ParserConfigurationException | RuntimeException e) {
            // not supported here: fine
        }
    }

    /** "dc:title" -> "title". The prefix a server picks does not matter. */
    private static String localName(Node node) {
        String name = node.getNodeName();
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private static List<Element> children(Element parent) {
        List<Element> result = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element) result.add((Element) node);
        }
        return result;
    }

    private static Element child(Element parent, String local) {
        for (Element element : children(parent)) {
            if (localName(element).equals(local)) return element;
        }
        return null;
    }

    private static Element findFirst(Element root, String local) {
        if (localName(root).equals(local)) return root;
        for (Element element : children(root)) {
            Element found = findFirst(element, local);
            if (found != null) return found;
        }
        return null;
    }

    private static String text(Element element) {
        if (element == null) return "";
        String content = element.getTextContent();
        return content == null ? "" : content.trim();
    }

    private static String attr(Element element, String local) {
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node attribute = attributes.item(i);
            if (localName(attribute).equals(local)) return attribute.getNodeValue();
        }
        return null;
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private static boolean isHttp(String url) {
        return url != null && (url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8));
    }

    /** Some servers leave spaces in an address. */
    private static String cleanUrl(String url) {
        return url.trim().replace(" ", "%20");
    }

    private static int toInt(String value, int fallback) {
        if (value == null) return fallback;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long toLong(String value) {
        if (value == null) return 0L;
        try {
            return Math.max(Long.parseLong(value.trim()), 0L);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    static String xmlEscape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&':
                    out.append("&amp;");
                    break;
                case '<':
                    out.append("&lt;");
                    break;
                case '>':
                    out.append("&gt;");
                    break;
                case '"':
                    out.append("&quot;");
                    break;
                case '\'':
                    out.append("&apos;");
                    break;
                default:
                    out.append(c);
            }
        }
        return out.toString();
    }
}
