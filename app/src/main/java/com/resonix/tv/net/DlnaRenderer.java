package com.resonix.tv.net;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/**
 * The "cast to TV" side of DLNA: this app as a UPnP MediaRenderer. A phone app (BubbleUPnP, VLC,
 * Windows "Cast to device", ...) finds it, sends a video address (SetAVTransportURI), says Play /
 * Pause / Seek / volume, and asks how far the movie is.
 *
 * This class is the protocol and the bookkeeping: the device description, the three services
 * (AVTransport, RenderingControl, ConnectionManager), the SOAP calls and the event service.
 * It does not play anything: it tells a {@link Host} what to do and is told by the host how the
 * playback is going ({@link #reportPlayback}, {@link #reportStopped}).
 *
 * Plain Java (no Android classes): tools/DlnaRendererSelfTest.java tests it on a computer.
 * Finding it on the network (SSDP) is {@link DlnaRendererSsdp}.
 */
public final class DlnaRenderer implements Closeable {

    public static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    public static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    public static final String RCS = "urn:schemas-upnp-org:service:RenderingControl:1";
    public static final String CM = "urn:schemas-upnp-org:service:ConnectionManager:1";
    public static final String[] SERVICE_TYPES = {AVT, RCS, CM};

    public static final String STATE_NO_MEDIA = "NO_MEDIA_PRESENT";
    public static final String STATE_STOPPED = "STOPPED";
    public static final String STATE_PLAYING = "PLAYING";
    public static final String STATE_PAUSED = "PAUSED_PLAYBACK";
    public static final String STATE_TRANSITIONING = "TRANSITIONING";

    /** What the app has to do. Called on server threads, never while the renderer's lock is held. */
    public interface Host {
        /** A new address was chosen (not playing yet: the controller will say Play). */
        void onSetUri(String uri, String metadata);

        /** Start playing [uri] from [startMs], or continue it when it is already open and paused. */
        void onPlay(String uri, String metadata, long startMs);

        void onPause();

        /** Stop and close the movie. */
        void onStop();

        void onSeek(long positionMs);

        void onVolume(int percent);

        void onMute(boolean muted);
    }

    private static final int MAX_URI = 4096;
    private static final int MAX_METADATA = 64 * 1024;
    private static final int MAX_SUBSCRIPTION_SECONDS = 1800;
    private static final long COMMAND_HOLD_MS = 1500;
    private static final Pattern TIME = Pattern.compile("^\\+?\\d+:\\d{2}:\\d{2}(\\.\\d+)?(/\\d+)?$");
    private static final Pattern CALLBACK = Pattern.compile("<([^>]+)>");

    /** Formats a player can usually open: what GetProtocolInfo tells the controller. */
    private static final String[] SINK_TYPES = {
            "video/mp4", "video/x-matroska", "video/x-msvideo", "video/avi", "video/mpeg", "video/quicktime",
            "video/x-ms-wmv", "video/webm", "video/mp2t", "video/3gpp", "video/x-flv", "video/x-m4v",
            "audio/mpeg", "audio/mp4", "audio/x-m4a", "audio/aac", "audio/flac", "audio/x-flac", "audio/wav",
            "audio/x-wav", "audio/ogg", "audio/x-ms-wma", "application/ogg", "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
    };

    // ------------------------------------------------------------------------------------------
    // Service descriptions
    // ------------------------------------------------------------------------------------------

    private static final class Var {
        final String name;
        final String type;
        final boolean evented;
        final List<String> allowed = new ArrayList<>();
        String defaultValue;
        int[] range;

        Var(String name, String type, boolean evented) {
            this.name = name;
            this.type = type;
            this.evented = evented;
        }

        Var allowed(String... values) {
            allowed.addAll(Arrays.asList(values));
            return this;
        }

        Var defaultValue(String value) {
            defaultValue = value;
            return this;
        }

        Var range(int min, int max, int step) {
            range = new int[]{min, max, step};
            return this;
        }
    }

    private static final class Act {
        final String name;
        /** {argument name, related state variable}. */
        final String[][] in;
        final String[][] out;

        Act(String name, String in, String out) {
            this.name = name;
            this.in = args(in);
            this.out = args(out);
        }

        private static String[][] args(String spec) {
            if (spec.isEmpty()) return new String[0][];
            String[] parts = spec.split(",");
            String[][] result = new String[parts.length][];
            for (int i = 0; i < parts.length; i++) result[i] = parts[i].split(":");
            return result;
        }
    }

    private static final class Service {
        final String key;
        final String type;
        final String id;
        final List<Act> actions = new ArrayList<>();
        final List<Var> variables = new ArrayList<>();

        Service(String key, String type) {
            this.key = key;
            this.type = type;
            this.id = "urn:upnp-org:serviceId:" + key;
        }

        String scpdPath() {
            return "/scpd/" + key + ".xml";
        }

        String controlPath() {
            return "/ctl/" + key;
        }

        String eventPath() {
            return "/evt/" + key;
        }

        Act find(String name) {
            for (Act act : actions) {
                if (act.name.equals(name)) return act;
            }
            return null;
        }
    }

    private static final Service AVTRANSPORT = new Service("AVTransport", AVT);
    private static final Service RENDERING = new Service("RenderingControl", RCS);
    private static final Service CONNECTION = new Service("ConnectionManager", CM);
    private static final Service[] SERVICES = {AVTRANSPORT, RENDERING, CONNECTION};

    static {
        Service a = AVTRANSPORT;
        a.variables.add(new Var("TransportState", "string", false)
                .allowed(STATE_STOPPED, STATE_PAUSED, STATE_PLAYING, STATE_TRANSITIONING, STATE_NO_MEDIA)
                .defaultValue(STATE_NO_MEDIA));
        a.variables.add(new Var("TransportStatus", "string", false).allowed("OK", "ERROR_OCCURRED").defaultValue("OK"));
        a.variables.add(new Var("PlaybackStorageMedium", "string", false).allowed("NONE", "NETWORK", "UNKNOWN").defaultValue("NONE"));
        a.variables.add(new Var("RecordStorageMedium", "string", false).allowed("NOT_IMPLEMENTED").defaultValue("NOT_IMPLEMENTED"));
        a.variables.add(new Var("PossiblePlaybackStorageMedia", "string", false).defaultValue("NETWORK"));
        a.variables.add(new Var("PossibleRecordStorageMedia", "string", false).defaultValue("NOT_IMPLEMENTED"));
        a.variables.add(new Var("CurrentPlayMode", "string", false).allowed("NORMAL").defaultValue("NORMAL"));
        a.variables.add(new Var("TransportPlaySpeed", "string", false).allowed("1").defaultValue("1"));
        a.variables.add(new Var("RecordMediumWriteStatus", "string", false).allowed("NOT_IMPLEMENTED").defaultValue("NOT_IMPLEMENTED"));
        a.variables.add(new Var("CurrentRecordQualityMode", "string", false).allowed("NOT_IMPLEMENTED").defaultValue("NOT_IMPLEMENTED"));
        a.variables.add(new Var("PossibleRecordQualityModes", "string", false).defaultValue("NOT_IMPLEMENTED"));
        a.variables.add(new Var("NumberOfTracks", "ui4", false).range(0, 1, 1).defaultValue("0"));
        a.variables.add(new Var("CurrentTrack", "ui4", false).range(0, 1, 1).defaultValue("0"));
        a.variables.add(new Var("CurrentTrackDuration", "string", false));
        a.variables.add(new Var("CurrentMediaDuration", "string", false));
        a.variables.add(new Var("CurrentTrackMetaData", "string", false));
        a.variables.add(new Var("CurrentTrackURI", "string", false));
        a.variables.add(new Var("AVTransportURI", "string", false));
        a.variables.add(new Var("AVTransportURIMetaData", "string", false));
        a.variables.add(new Var("NextAVTransportURI", "string", false));
        a.variables.add(new Var("NextAVTransportURIMetaData", "string", false));
        a.variables.add(new Var("RelativeTimePosition", "string", false));
        a.variables.add(new Var("AbsoluteTimePosition", "string", false));
        a.variables.add(new Var("RelativeCounterPosition", "i4", false));
        a.variables.add(new Var("AbsoluteCounterPosition", "ui4", false));
        a.variables.add(new Var("CurrentTransportActions", "string", false));
        a.variables.add(new Var("LastChange", "string", true));
        a.variables.add(new Var("A_ARG_TYPE_SeekMode", "string", false).allowed("REL_TIME", "ABS_TIME", "TRACK_NR"));
        a.variables.add(new Var("A_ARG_TYPE_SeekTarget", "string", false));
        a.variables.add(new Var("A_ARG_TYPE_InstanceID", "ui4", false));
        a.actions.add(new Act("SetAVTransportURI", "InstanceID:A_ARG_TYPE_InstanceID,CurrentURI:AVTransportURI,CurrentURIMetaData:AVTransportURIMetaData", ""));
        a.actions.add(new Act("GetMediaInfo", "InstanceID:A_ARG_TYPE_InstanceID",
                "NrTracks:NumberOfTracks,MediaDuration:CurrentMediaDuration,CurrentURI:AVTransportURI,CurrentURIMetaData:AVTransportURIMetaData,"
                        + "NextURI:NextAVTransportURI,NextURIMetaData:NextAVTransportURIMetaData,PlayMedium:PlaybackStorageMedium,"
                        + "RecordMedium:RecordStorageMedium,WriteStatus:RecordMediumWriteStatus"));
        a.actions.add(new Act("GetTransportInfo", "InstanceID:A_ARG_TYPE_InstanceID",
                "CurrentTransportState:TransportState,CurrentTransportStatus:TransportStatus,CurrentSpeed:TransportPlaySpeed"));
        a.actions.add(new Act("GetPositionInfo", "InstanceID:A_ARG_TYPE_InstanceID",
                "Track:CurrentTrack,TrackDuration:CurrentTrackDuration,TrackMetaData:CurrentTrackMetaData,TrackURI:CurrentTrackURI,"
                        + "RelTime:RelativeTimePosition,AbsTime:AbsoluteTimePosition,RelCount:RelativeCounterPosition,AbsCount:AbsoluteCounterPosition"));
        a.actions.add(new Act("GetDeviceCapabilities", "InstanceID:A_ARG_TYPE_InstanceID",
                "PlayMedia:PossiblePlaybackStorageMedia,RecMedia:PossibleRecordStorageMedia,RecQualityModes:PossibleRecordQualityModes"));
        a.actions.add(new Act("GetTransportSettings", "InstanceID:A_ARG_TYPE_InstanceID",
                "PlayMode:CurrentPlayMode,RecQualityMode:CurrentRecordQualityMode"));
        a.actions.add(new Act("Stop", "InstanceID:A_ARG_TYPE_InstanceID", ""));
        a.actions.add(new Act("Play", "InstanceID:A_ARG_TYPE_InstanceID,Speed:TransportPlaySpeed", ""));
        a.actions.add(new Act("Pause", "InstanceID:A_ARG_TYPE_InstanceID", ""));
        a.actions.add(new Act("Seek", "InstanceID:A_ARG_TYPE_InstanceID,Unit:A_ARG_TYPE_SeekMode,Target:A_ARG_TYPE_SeekTarget", ""));
        a.actions.add(new Act("Next", "InstanceID:A_ARG_TYPE_InstanceID", ""));
        a.actions.add(new Act("Previous", "InstanceID:A_ARG_TYPE_InstanceID", ""));
        a.actions.add(new Act("GetCurrentTransportActions", "InstanceID:A_ARG_TYPE_InstanceID", "Actions:CurrentTransportActions"));

        Service r = RENDERING;
        r.variables.add(new Var("PresetNameList", "string", false));
        r.variables.add(new Var("LastChange", "string", true));
        r.variables.add(new Var("Mute", "boolean", false).defaultValue("0"));
        r.variables.add(new Var("Volume", "ui2", false).range(0, 100, 1).defaultValue("100"));
        r.variables.add(new Var("A_ARG_TYPE_Channel", "string", false).allowed("Master"));
        r.variables.add(new Var("A_ARG_TYPE_InstanceID", "ui4", false));
        r.variables.add(new Var("A_ARG_TYPE_PresetName", "string", false).allowed("FactoryDefaults"));
        r.actions.add(new Act("ListPresets", "InstanceID:A_ARG_TYPE_InstanceID", "CurrentPresetNameList:PresetNameList"));
        r.actions.add(new Act("SelectPreset", "InstanceID:A_ARG_TYPE_InstanceID,PresetName:A_ARG_TYPE_PresetName", ""));
        r.actions.add(new Act("GetMute", "InstanceID:A_ARG_TYPE_InstanceID,Channel:A_ARG_TYPE_Channel", "CurrentMute:Mute"));
        r.actions.add(new Act("SetMute", "InstanceID:A_ARG_TYPE_InstanceID,Channel:A_ARG_TYPE_Channel,DesiredMute:Mute", ""));
        r.actions.add(new Act("GetVolume", "InstanceID:A_ARG_TYPE_InstanceID,Channel:A_ARG_TYPE_Channel", "CurrentVolume:Volume"));
        r.actions.add(new Act("SetVolume", "InstanceID:A_ARG_TYPE_InstanceID,Channel:A_ARG_TYPE_Channel,DesiredVolume:Volume", ""));

        Service c = CONNECTION;
        c.variables.add(new Var("SourceProtocolInfo", "string", true));
        c.variables.add(new Var("SinkProtocolInfo", "string", true));
        c.variables.add(new Var("CurrentConnectionIDs", "string", true));
        c.variables.add(new Var("A_ARG_TYPE_ConnectionStatus", "string", false)
                .allowed("OK", "ContentFormatMismatch", "InsufficientBandwidth", "UnreliableChannel", "Unknown"));
        c.variables.add(new Var("A_ARG_TYPE_ConnectionManager", "string", false));
        c.variables.add(new Var("A_ARG_TYPE_Direction", "string", false).allowed("Input", "Output"));
        c.variables.add(new Var("A_ARG_TYPE_ProtocolInfo", "string", false));
        c.variables.add(new Var("A_ARG_TYPE_ConnectionID", "i4", false));
        c.variables.add(new Var("A_ARG_TYPE_AVTransportID", "i4", false));
        c.variables.add(new Var("A_ARG_TYPE_RcsID", "i4", false));
        c.actions.add(new Act("GetProtocolInfo", "", "Source:SourceProtocolInfo,Sink:SinkProtocolInfo"));
        c.actions.add(new Act("GetCurrentConnectionIDs", "", "ConnectionIDs:CurrentConnectionIDs"));
        c.actions.add(new Act("GetCurrentConnectionInfo", "ConnectionID:A_ARG_TYPE_ConnectionID",
                "RcsID:A_ARG_TYPE_RcsID,AVTransportID:A_ARG_TYPE_AVTransportID,ProtocolInfo:A_ARG_TYPE_ProtocolInfo,"
                        + "PeerConnectionManager:A_ARG_TYPE_ConnectionManager,PeerConnectionID:A_ARG_TYPE_ConnectionID,"
                        + "Direction:A_ARG_TYPE_Direction,Status:A_ARG_TYPE_ConnectionStatus"));
    }

    /** The finished service description (SCPD) of one service. */
    static String scpd(Service service) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
        xml.append("<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>");
        for (Act act : service.actions) {
            xml.append("<action><name>").append(act.name).append("</name><argumentList>");
            for (String[] in : act.in) argument(xml, in, "in");
            for (String[] out : act.out) argument(xml, out, "out");
            xml.append("</argumentList></action>");
        }
        xml.append("</actionList><serviceStateTable>");
        for (Var v : service.variables) {
            xml.append("<stateVariable sendEvents=\"").append(v.evented ? "yes" : "no").append("\"><name>").append(v.name)
                    .append("</name><dataType>").append(v.type).append("</dataType>");
            if (v.defaultValue != null) xml.append("<defaultValue>").append(DlnaProtocol.xmlEscape(v.defaultValue)).append("</defaultValue>");
            if (!v.allowed.isEmpty()) {
                xml.append("<allowedValueList>");
                for (String value : v.allowed) xml.append("<allowedValue>").append(value).append("</allowedValue>");
                xml.append("</allowedValueList>");
            }
            if (v.range != null) {
                xml.append("<allowedValueRange><minimum>").append(v.range[0]).append("</minimum><maximum>").append(v.range[1])
                        .append("</maximum><step>").append(v.range[2]).append("</step></allowedValueRange>");
            }
            xml.append("</stateVariable>");
        }
        return xml.append("</serviceStateTable></scpd>").toString();
    }

    private static void argument(StringBuilder xml, String[] arg, String direction) {
        xml.append("<argument><name>").append(arg[0]).append("</name><direction>").append(direction)
                .append("</direction><relatedStateVariable>").append(arg[1]).append("</relatedStateVariable></argument>");
    }

    /** For the self-test: the service descriptions as text, by service key. */
    static Map<String, String> allScpds() {
        Map<String, String> result = new LinkedHashMap<>();
        for (Service s : SERVICES) result.put(s.key, scpd(s));
        return result;
    }

    // ------------------------------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------------------------------

    private final String udn;
    private final String friendlyName;
    private final String serverHeader;
    private final Host host;
    private final Object lock = new Object();
    private final ExecutorService events = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "upnp-events");
        thread.setDaemon(true);
        return thread;
    });
    private UpnpHttpServer http;

    // guarded by lock
    private String avUri = "";
    private String avMeta = "";
    private String transportState = STATE_NO_MEDIA;
    private long positionMs;
    private long durationMs;
    private long pendingSeekMs = -1;
    private long holdStateUntil;
    private int volume = 100;
    private boolean muted;
    private String lastAvtEvent = "";
    private String lastRcsEvent = "";

    private static final class Subscription {
        final String sid;
        final Service service;
        final List<String> callbacks;
        long expiresAt;
        long seq;

        Subscription(String sid, Service service, List<String> callbacks, long expiresAt) {
            this.sid = sid;
            this.service = service;
            this.callbacks = callbacks;
            this.expiresAt = expiresAt;
        }
    }

    private final Map<String, Subscription> subscriptions = new HashMap<>(); // guarded by itself

    private static final class UpnpError extends Exception {
        final int code;

        UpnpError(int code, String description) {
            super(description);
            this.code = code;
        }
    }

    /**
     * @param udn the device's permanent unique name, "uuid:..." (keep it between runs)
     * @param serverHeader e.g. "Android/14 UPnP/1.0 ResonixTV/1.0"
     */
    public DlnaRenderer(String udn, String friendlyName, String serverHeader, Host host) {
        this.udn = udn;
        this.friendlyName = friendlyName;
        this.serverHeader = serverHeader;
        this.host = host;
    }

    /** Starts the HTTP side and returns its port. */
    public int start(InetAddress bind, int preferredPort) throws IOException {
        http = new UpnpHttpServer(bind, preferredPort, this::handle);
        return http.port();
    }

    public int port() {
        return http == null ? 0 : http.port();
    }

    @Override
    public void close() {
        if (http != null) http.close();
        events.shutdownNow();
    }

    /** The current state, for the self-test and the log. */
    public String transportState() {
        synchronized (lock) {
            return transportState;
        }
    }

    // ------------------------------------------------------------------------------------------
    // Reports from the app
    // ------------------------------------------------------------------------------------------

    /**
     * How the playback of [uri] is going. [state] is one of the STATE_ values. Reports for another
     * address than the one the controller chose last are ignored (a movie that is being replaced).
     */
    public void reportPlayback(String uri, String state, long positionMs, long durationMs) {
        boolean changed;
        synchronized (lock) {
            if (avUri.isEmpty() || !avUri.equals(uri) || !isState(state)) return;
            this.positionMs = Math.max(positionMs, 0);
            long oldDuration = this.durationMs;
            this.durationMs = Math.max(durationMs, 0);
            boolean held = System.currentTimeMillis() < holdStateUntil;
            // Just after a command the player may still report the old state: the controller's
            // command wins for a moment so the display does not flicker back.
            if (!held || state.equals(transportState)) transportState = state;
            changed = oldDuration != this.durationMs;
        }
        fireAvt(changed);
    }

    /** The movie was closed (finished, BACK pressed, stopped by the controller). */
    public void reportStopped(String uri) {
        synchronized (lock) {
            if (avUri.isEmpty() || !avUri.equals(uri)) return;
            transportState = STATE_STOPPED;
            positionMs = 0;
            holdStateUntil = 0;
        }
        fireAvt(false);
    }

    private static boolean isState(String state) {
        return STATE_PLAYING.equals(state) || STATE_PAUSED.equals(state) || STATE_STOPPED.equals(state)
                || STATE_TRANSITIONING.equals(state);
    }

    // ------------------------------------------------------------------------------------------
    // HTTP routing
    // ------------------------------------------------------------------------------------------

    private UpnpHttpServer.Response handle(UpnpHttpServer.Request request) {
        String method = request.method;
        if (method.equals("GET") || method.equals("HEAD")) {
            if (request.path.equals("/desc.xml")) return xml(description());
            for (Service service : SERVICES) {
                if (request.path.equals(service.scpdPath())) return xml(scpd(service));
            }
            return null;
        }
        for (Service service : SERVICES) {
            if (method.equals("POST") && request.path.equals(service.controlPath())) return control(service, request);
            if (request.path.equals(service.eventPath())) {
                if (method.equals("SUBSCRIBE")) return subscribe(service, request);
                if (method.equals("UNSUBSCRIBE")) return unsubscribe(service, request);
            }
        }
        return null;
    }

    private UpnpHttpServer.Response xml(String xml) {
        return UpnpHttpServer.Response.xml(200, "OK", xml).header("SERVER", serverHeader);
    }

    String description() {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
        xml.append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">");
        xml.append("<specVersion><major>1</major><minor>0</minor></specVersion><device>");
        xml.append("<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>");
        xml.append("<deviceType>").append(DEVICE_TYPE).append("</deviceType>");
        xml.append("<friendlyName>").append(DlnaProtocol.xmlEscape(friendlyName)).append("</friendlyName>");
        xml.append("<manufacturer>ResonixTV</manufacturer><modelName>ResonixTV</modelName>");
        xml.append("<modelDescription>ResonixTV media player</modelDescription><modelNumber>1</modelNumber>");
        xml.append("<UDN>").append(DlnaProtocol.xmlEscape(udn)).append("</UDN><serviceList>");
        for (Service service : SERVICES) {
            xml.append("<service><serviceType>").append(service.type).append("</serviceType><serviceId>").append(service.id)
                    .append("</serviceId><SCPDURL>").append(service.scpdPath()).append("</SCPDURL><controlURL>")
                    .append(service.controlPath()).append("</controlURL><eventSubURL>").append(service.eventPath())
                    .append("</eventSubURL></service>");
        }
        return xml.append("</serviceList></device></root>").toString();
    }

    // ------------------------------------------------------------------------------------------
    // SOAP control
    // ------------------------------------------------------------------------------------------

    private UpnpHttpServer.Response control(Service service, UpnpHttpServer.Request request) {
        Element action = null;
        try {
            Document document = DlnaProtocol.parseXml(request.text());
            Element body = DlnaProtocol.findFirst(document.getDocumentElement(), "Body");
            if (body != null) {
                List<Element> inside = DlnaProtocol.children(body);
                if (!inside.isEmpty()) action = inside.get(0);
            }
        } catch (DlnaException e) {
            return fault(401, "Invalid Action");
        }
        if (action == null) return fault(401, "Invalid Action");
        Act act = service.find(DlnaProtocol.localName(action));
        if (act == null) return fault(401, "Invalid Action");

        Map<String, String> args = new HashMap<>();
        for (Element argument : DlnaProtocol.children(action)) {
            args.put(DlnaProtocol.localName(argument), argument.getTextContent() == null ? "" : argument.getTextContent());
        }
        for (String[] in : act.in) {
            boolean optional = in[0].endsWith("MetaData") || in[0].equals("Speed");
            if (!optional && !args.containsKey(in[0])) return fault(402, "Invalid Args");
        }
        try {
            Map<String, String> out;
            if (service == AVTRANSPORT) out = avTransport(act.name, args);
            else if (service == RENDERING) out = renderingControl(act.name, args);
            else out = connectionManager(act.name, args);
            return soapResponse(service, act, out);
        } catch (UpnpError e) {
            return fault(e.code, e.getMessage());
        }
    }

    private UpnpHttpServer.Response soapResponse(Service service, Act act, Map<String, String> out) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
        xml.append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">");
        xml.append("<s:Body><u:").append(act.name).append("Response xmlns:u=\"").append(service.type).append("\">");
        for (String[] arg : act.out) {
            String value = out.get(arg[0]);
            xml.append('<').append(arg[0]).append('>').append(DlnaProtocol.xmlEscape(value == null ? "" : value))
                    .append("</").append(arg[0]).append('>');
        }
        xml.append("</u:").append(act.name).append("Response></s:Body></s:Envelope>");
        return UpnpHttpServer.Response.xml(200, "OK", xml.toString()).header("EXT", "").header("SERVER", serverHeader);
    }

    private UpnpHttpServer.Response fault(int code, String description) {
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>"
                + "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>" + code + "</errorCode><errorDescription>"
                + DlnaProtocol.xmlEscape(description) + "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>";
        return UpnpHttpServer.Response.xml(500, "Internal Server Error", xml).header("EXT", "").header("SERVER", serverHeader);
    }

    private static void requireInstance(Map<String, String> args) throws UpnpError {
        String id = args.get("InstanceID");
        if (id == null || !id.trim().equals("0")) throw new UpnpError(718, "Invalid InstanceID");
    }

    // ---- AVTransport

    private Map<String, String> avTransport(String action, Map<String, String> args) throws UpnpError {
        requireInstance(args);
        Map<String, String> out = new HashMap<>();
        switch (action) {
            case "SetAVTransportURI":
                setUri(args.get("CurrentURI"), args.get("CurrentURIMetaData"));
                break;
            case "Play":
                play();
                break;
            case "Pause":
                pause();
                break;
            case "Stop":
                stop();
                break;
            case "Seek":
                seek(nonNull(args.get("Unit")).trim(), nonNull(args.get("Target")).trim());
                break;
            case "Next":
            case "Previous":
                throw new UpnpError(701, "Transition not available");
            case "GetTransportInfo":
                synchronized (lock) {
                    out.put("CurrentTransportState", transportState);
                }
                out.put("CurrentTransportStatus", "OK");
                out.put("CurrentSpeed", "1");
                break;
            case "GetPositionInfo":
                synchronized (lock) {
                    boolean media = !avUri.isEmpty();
                    out.put("Track", media ? "1" : "0");
                    out.put("TrackDuration", formatTime(durationMs));
                    out.put("TrackMetaData", avMeta);
                    out.put("TrackURI", avUri);
                    out.put("RelTime", formatTime(positionMs));
                    out.put("AbsTime", formatTime(positionMs));
                }
                out.put("RelCount", "2147483647");
                out.put("AbsCount", "2147483647");
                break;
            case "GetMediaInfo":
                synchronized (lock) {
                    boolean media = !avUri.isEmpty();
                    out.put("NrTracks", media ? "1" : "0");
                    out.put("MediaDuration", formatTime(durationMs));
                    out.put("CurrentURI", avUri);
                    out.put("CurrentURIMetaData", avMeta);
                    out.put("PlayMedium", media ? "NETWORK" : "NONE");
                }
                out.put("NextURI", "");
                out.put("NextURIMetaData", "");
                out.put("RecordMedium", "NOT_IMPLEMENTED");
                out.put("WriteStatus", "NOT_IMPLEMENTED");
                break;
            case "GetDeviceCapabilities":
                out.put("PlayMedia", "NETWORK");
                out.put("RecMedia", "NOT_IMPLEMENTED");
                out.put("RecQualityModes", "NOT_IMPLEMENTED");
                break;
            case "GetTransportSettings":
                out.put("PlayMode", "NORMAL");
                out.put("RecQualityMode", "NOT_IMPLEMENTED");
                break;
            case "GetCurrentTransportActions":
                synchronized (lock) {
                    out.put("Actions", actions());
                }
                break;
            default:
                throw new UpnpError(401, "Invalid Action");
        }
        return out;
    }

    private void setUri(String uri, String metadata) throws UpnpError {
        String address = uri == null ? "" : uri.trim();
        String meta = metadata == null ? "" : metadata.trim();
        if (address.length() > MAX_URI || meta.length() > MAX_METADATA) throw new UpnpError(402, "Invalid Args");
        // Only web addresses: a controller must not be able to make the TV open a local file or a content:// address.
        if (!address.isEmpty() && !isHttp(address)) throw new UpnpError(716, "Resource not found");
        synchronized (lock) {
            avUri = address;
            avMeta = meta;
            transportState = address.isEmpty() ? STATE_NO_MEDIA : STATE_STOPPED;
            positionMs = 0;
            durationMs = 0;
            pendingSeekMs = -1;
            holdStateUntil = 0;
        }
        fireAvt(false);
        if (address.isEmpty()) {
            try {
                host.onStop();
            } catch (RuntimeException ignored) {
                // the app's problem: the controller still gets its answer
            }
        } else {
            try {
                host.onSetUri(address, meta);
            } catch (RuntimeException ignored) {
                // see above
            }
        }
    }

    private void play() throws UpnpError {
        String uri;
        String meta;
        long start;
        synchronized (lock) {
            if (avUri.isEmpty()) throw new UpnpError(701, "Transition not available");
            if (transportState.equals(STATE_PLAYING)) return;
            // Resuming a paused movie: the player may still report "paused" for a moment, so the
            // command wins briefly. A new movie has no old state to hold back.
            boolean resuming = transportState.equals(STATE_PAUSED);
            transportState = resuming ? STATE_PLAYING : STATE_TRANSITIONING;
            holdStateUntil = resuming ? System.currentTimeMillis() + COMMAND_HOLD_MS : 0;
            uri = avUri;
            meta = avMeta;
            start = Math.max(pendingSeekMs, 0);
            pendingSeekMs = -1;
        }
        fireAvt(false);
        try {
            host.onPlay(uri, meta, start);
        } catch (RuntimeException ignored) {
            // see setUri
        }
    }

    private void pause() throws UpnpError {
        synchronized (lock) {
            if (transportState.equals(STATE_PLAYING) || transportState.equals(STATE_TRANSITIONING)) {
                transportState = STATE_PAUSED;
                holdStateUntil = System.currentTimeMillis() + COMMAND_HOLD_MS;
            } else if (!transportState.equals(STATE_PAUSED)) {
                throw new UpnpError(701, "Transition not available");
            }
        }
        fireAvt(false);
        try {
            host.onPause();
        } catch (RuntimeException ignored) {
            // see setUri
        }
    }

    private void stop() {
        synchronized (lock) {
            transportState = avUri.isEmpty() ? STATE_NO_MEDIA : STATE_STOPPED;
            positionMs = 0;
            pendingSeekMs = -1;
            holdStateUntil = System.currentTimeMillis() + COMMAND_HOLD_MS;
        }
        fireAvt(false);
        try {
            host.onStop();
        } catch (RuntimeException ignored) {
            // see setUri
        }
    }

    private void seek(String unit, String target) throws UpnpError {
        long ms;
        if (unit.equals("REL_TIME") || unit.equals("ABS_TIME")) {
            if (!TIME.matcher(target).matches()) throw new UpnpError(711, "Illegal seek target");
            ms = DlnaProtocol.parseDuration(target.startsWith("+") ? target.substring(1) : target);
        } else if (unit.equals("TRACK_NR")) {
            if (!target.equals("1") && !target.equals("0")) throw new UpnpError(711, "Illegal seek target");
            ms = 0;
        } else {
            throw new UpnpError(710, "Seek mode not supported");
        }
        boolean active;
        synchronized (lock) {
            if (avUri.isEmpty()) throw new UpnpError(701, "Transition not available");
            active = transportState.equals(STATE_PLAYING) || transportState.equals(STATE_PAUSED)
                    || transportState.equals(STATE_TRANSITIONING);
            if (active) positionMs = ms;
            else pendingSeekMs = ms;
        }
        if (active) {
            try {
                host.onSeek(ms);
            } catch (RuntimeException ignored) {
                // see setUri
            }
        }
    }

    /** Caller holds the lock. */
    private String actions() {
        if (transportState.equals(STATE_PLAYING) || transportState.equals(STATE_TRANSITIONING)) return "Pause,Stop,Seek";
        if (transportState.equals(STATE_PAUSED)) return "Play,Stop,Seek";
        if (transportState.equals(STATE_STOPPED)) return "Play,Seek";
        return "";
    }

    // ---- RenderingControl

    private Map<String, String> renderingControl(String action, Map<String, String> args) throws UpnpError {
        requireInstance(args);
        Map<String, String> out = new HashMap<>();
        switch (action) {
            case "ListPresets":
                out.put("CurrentPresetNameList", "FactoryDefaults");
                break;
            case "SelectPreset":
                break;
            case "GetVolume":
                requireMaster(args);
                synchronized (lock) {
                    out.put("CurrentVolume", String.valueOf(volume));
                }
                break;
            case "SetVolume": {
                requireMaster(args);
                int wanted;
                try {
                    wanted = Integer.parseInt(nonNull(args.get("DesiredVolume")).trim());
                } catch (NumberFormatException e) {
                    throw new UpnpError(402, "Invalid Args");
                }
                int level = Math.max(0, Math.min(100, wanted));
                synchronized (lock) {
                    volume = level;
                }
                fireRcs();
                try {
                    host.onVolume(level);
                } catch (RuntimeException ignored) {
                    // see setUri
                }
                break;
            }
            case "GetMute":
                requireMaster(args);
                synchronized (lock) {
                    out.put("CurrentMute", muted ? "1" : "0");
                }
                break;
            case "SetMute": {
                requireMaster(args);
                String wanted = nonNull(args.get("DesiredMute")).trim().toLowerCase(Locale.ROOT);
                boolean value;
                if (wanted.equals("1") || wanted.equals("true") || wanted.equals("yes")) value = true;
                else if (wanted.equals("0") || wanted.equals("false") || wanted.equals("no")) value = false;
                else throw new UpnpError(402, "Invalid Args");
                synchronized (lock) {
                    muted = value;
                }
                fireRcs();
                try {
                    host.onMute(value);
                } catch (RuntimeException ignored) {
                    // see setUri
                }
                break;
            }
            default:
                throw new UpnpError(401, "Invalid Action");
        }
        return out;
    }

    private static void requireMaster(Map<String, String> args) throws UpnpError {
        if (!nonNull(args.get("Channel")).trim().equals("Master")) throw new UpnpError(402, "Invalid Args");
    }

    // ---- ConnectionManager

    private Map<String, String> connectionManager(String action, Map<String, String> args) throws UpnpError {
        Map<String, String> out = new HashMap<>();
        switch (action) {
            case "GetProtocolInfo":
                out.put("Source", "");
                out.put("Sink", sinkProtocolInfo());
                break;
            case "GetCurrentConnectionIDs":
                out.put("ConnectionIDs", "0");
                break;
            case "GetCurrentConnectionInfo":
                if (!nonNull(args.get("ConnectionID")).trim().equals("0")) throw new UpnpError(706, "Invalid connection reference");
                out.put("RcsID", "0");
                out.put("AVTransportID", "0");
                out.put("ProtocolInfo", "");
                out.put("PeerConnectionManager", "");
                out.put("PeerConnectionID", "-1");
                out.put("Direction", "Input");
                out.put("Status", "OK");
                break;
            default:
                throw new UpnpError(401, "Invalid Action");
        }
        return out;
    }

    static String sinkProtocolInfo() {
        StringBuilder list = new StringBuilder();
        for (String type : SINK_TYPES) {
            if (list.length() > 0) list.append(',');
            list.append("http-get:*:").append(type).append(":*");
        }
        return list.toString();
    }

    // ------------------------------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------------------------------

    private UpnpHttpServer.Response subscribe(Service service, UpnpHttpServer.Request request) {
        String timeoutHeader = request.header("timeout");
        int seconds = MAX_SUBSCRIPTION_SECONDS;
        if (timeoutHeader != null && timeoutHeader.toLowerCase(Locale.ROOT).startsWith("second-")) {
            try {
                int asked = Integer.parseInt(timeoutHeader.substring(7).trim());
                if (asked > 0) seconds = Math.min(asked, MAX_SUBSCRIPTION_SECONDS);
            } catch (NumberFormatException ignored) {
                // keep the default
            }
        }
        long expiresAt = System.currentTimeMillis() + seconds * 1000L;
        String sid = request.header("sid");
        Subscription subscription;
        if (sid != null) { // a renewal
            synchronized (subscriptions) {
                subscription = subscriptions.get(sid);
                if (subscription == null || subscription.service != service) {
                    return UpnpHttpServer.Response.empty(412, "Precondition Failed");
                }
                subscription.expiresAt = expiresAt;
            }
            return subscribed(sid, seconds);
        }
        List<String> callbacks = new ArrayList<>();
        String callbackHeader = request.header("callback");
        if (callbackHeader != null) {
            Matcher matcher = CALLBACK.matcher(callbackHeader);
            while (matcher.find()) {
                String url = matcher.group(1).trim();
                if (url.regionMatches(true, 0, "http://", 0, 7)) callbacks.add(url);
            }
        }
        String nt = request.header("nt");
        if (callbacks.isEmpty() || nt == null || !nt.trim().equalsIgnoreCase("upnp:event")) {
            return UpnpHttpServer.Response.empty(412, "Precondition Failed");
        }
        String newSid = "uuid:" + UUID.randomUUID();
        subscription = new Subscription(newSid, service, callbacks, expiresAt);
        synchronized (subscriptions) {
            subscriptions.put(newSid, subscription);
        }
        final Subscription created = subscription;
        // The first event (the whole state) follows the answer.
        runEvent(() -> deliver(created, fullEvent(created.service)));
        return subscribed(newSid, seconds);
    }

    private UpnpHttpServer.Response subscribed(String sid, int seconds) {
        return UpnpHttpServer.Response.empty(200, "OK").header("SID", sid).header("TIMEOUT", "Second-" + seconds)
                .header("SERVER", serverHeader);
    }

    private UpnpHttpServer.Response unsubscribe(Service service, UpnpHttpServer.Request request) {
        String sid = request.header("sid");
        synchronized (subscriptions) {
            Subscription subscription = sid == null ? null : subscriptions.get(sid);
            if (subscription == null || subscription.service != service) {
                return UpnpHttpServer.Response.empty(412, "Precondition Failed");
            }
            subscriptions.remove(sid);
        }
        return UpnpHttpServer.Response.empty(200, "OK");
    }

    /** Number of live subscriptions (for the self-test). */
    public int subscriptionCountForTest() {
        synchronized (subscriptions) {
            return subscriptions.size();
        }
    }

    private void fireAvt(boolean force) {
        String lastChange;
        synchronized (lock) {
            lastChange = avtLastChange();
            if (!force && lastChange.equals(lastAvtEvent)) return;
            lastAvtEvent = lastChange;
        }
        broadcast(AVTRANSPORT, propertySet("LastChange", lastChange));
    }

    private void fireRcs() {
        String lastChange;
        synchronized (lock) {
            lastChange = rcsLastChange();
            if (lastChange.equals(lastRcsEvent)) return;
            lastRcsEvent = lastChange;
        }
        broadcast(RENDERING, propertySet("LastChange", lastChange));
    }

    private void broadcast(Service service, String body) {
        List<Subscription> targets = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (subscriptions) {
            Iterator<Subscription> it = subscriptions.values().iterator();
            while (it.hasNext()) {
                Subscription subscription = it.next();
                if (subscription.expiresAt < now) it.remove();
                else if (subscription.service == service) targets.add(subscription);
            }
        }
        if (targets.isEmpty()) return;
        runEvent(() -> {
            for (Subscription subscription : targets) deliver(subscription, body);
        });
    }

    private void runEvent(Runnable task) {
        try {
            events.execute(task);
        } catch (RuntimeException ignored) {
            // closed
        }
    }

    private void deliver(Subscription subscription, String body) {
        long seq;
        synchronized (subscription) {
            seq = subscription.seq++;
        }
        for (String callback : subscription.callbacks) {
            if (sendNotify(callback, subscription.sid, seq, body)) return;
        }
        synchronized (subscriptions) {
            subscriptions.remove(subscription.sid);
        }
    }

    private String fullEvent(Service service) {
        if (service == AVTRANSPORT) {
            synchronized (lock) {
                return propertySet("LastChange", avtLastChange());
            }
        }
        if (service == RENDERING) {
            synchronized (lock) {
                return propertySet("LastChange", rcsLastChange());
            }
        }
        return "<?xml version=\"1.0\"?><e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                + "<e:property><SourceProtocolInfo></SourceProtocolInfo></e:property>"
                + "<e:property><SinkProtocolInfo>" + DlnaProtocol.xmlEscape(sinkProtocolInfo()) + "</SinkProtocolInfo></e:property>"
                + "<e:property><CurrentConnectionIDs>0</CurrentConnectionIDs></e:property></e:propertyset>";
    }

    private static String propertySet(String name, String value) {
        return "<?xml version=\"1.0\"?><e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\"><e:property><" + name + ">"
                + DlnaProtocol.xmlEscape(value) + "</" + name + "></e:property></e:propertyset>";
    }

    /** Caller holds the lock. */
    private String avtLastChange() {
        boolean media = !avUri.isEmpty();
        String duration = formatTime(durationMs);
        StringBuilder xml = new StringBuilder("<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\"><InstanceID val=\"0\">");
        eventValue(xml, "TransportState", transportState);
        eventValue(xml, "TransportStatus", "OK");
        eventValue(xml, "PlaybackStorageMedium", media ? "NETWORK" : "NONE");
        eventValue(xml, "CurrentPlayMode", "NORMAL");
        eventValue(xml, "TransportPlaySpeed", "1");
        eventValue(xml, "NumberOfTracks", media ? "1" : "0");
        eventValue(xml, "CurrentTrack", media ? "1" : "0");
        eventValue(xml, "CurrentTransportActions", actions());
        eventValue(xml, "AVTransportURI", avUri);
        eventValue(xml, "AVTransportURIMetaData", avMeta);
        eventValue(xml, "CurrentTrackURI", avUri);
        eventValue(xml, "CurrentTrackMetaData", avMeta);
        eventValue(xml, "CurrentMediaDuration", duration);
        eventValue(xml, "CurrentTrackDuration", duration);
        return xml.append("</InstanceID></Event>").toString();
    }

    /** Caller holds the lock. */
    private String rcsLastChange() {
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\"><InstanceID val=\"0\">"
                + "<Volume channel=\"Master\" val=\"" + volume + "\"/><Mute channel=\"Master\" val=\"" + (muted ? 1 : 0) + "\"/>"
                + "</InstanceID></Event>";
    }

    private static void eventValue(StringBuilder xml, String name, String value) {
        xml.append('<').append(name).append(" val=\"").append(DlnaProtocol.xmlEscape(value)).append("\"/>");
    }

    /** NOTIFY is not an HTTP method that HttpURLConnection knows, so it is written by hand. */
    private static boolean sendNotify(String callback, String sid, long seq, String body) {
        try {
            URL url = new URL(callback);
            int port = url.getPort() > 0 ? url.getPort() : 80;
            String path = url.getFile().isEmpty() ? "/" : url.getFile();
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(url.getHost(), port), 3000);
                socket.setSoTimeout(5000);
                String head = "NOTIFY " + path + " HTTP/1.1\r\nHOST: " + url.getHost() + ":" + port + "\r\n"
                        + "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nNT: upnp:event\r\nNTS: upnp:propchange\r\n"
                        + "SID: " + sid + "\r\nSEQ: " + seq + "\r\nCONTENT-LENGTH: " + data.length + "\r\nCONNECTION: close\r\n\r\n";
                OutputStream out = socket.getOutputStream();
                out.write(head.getBytes(StandardCharsets.ISO_8859_1));
                out.write(data);
                out.flush();
                InputStream in = socket.getInputStream();
                byte[] status = new byte[12];
                int read = 0;
                while (read < status.length) {
                    int n = in.read(status, read, status.length - read);
                    if (n < 0) break;
                    read += n;
                }
                String line = new String(status, 0, read, StandardCharsets.ISO_8859_1);
                return line.startsWith("HTTP/1.") && line.length() >= 12 && line.charAt(9) == '2';
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------------------------------

    /** 90500 ms -> "0:01:30". */
    static String formatTime(long ms) {
        long seconds = Math.max(ms, 0) / 1000;
        return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, (seconds % 3600) / 60, seconds % 60);
    }

    private static boolean isHttp(String url) {
        return url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8);
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

}
