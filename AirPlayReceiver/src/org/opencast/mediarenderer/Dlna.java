package org.opencast.mediarenderer;

import android.util.Log;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * UPnP MediaRenderer:1 — device description, SOAP control for AVTransport,
 * RenderingControl and ConnectionManager, and GENA eventing.
 */
final class Dlna implements Player.Listener {
    private static final String TAG = "OpenCast.Dlna";

    static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    static final String RCS = "urn:schemas-upnp-org:service:RenderingControl:1";
    static final String CM = "urn:schemas-upnp-org:service:ConnectionManager:1";
    static final String[] SERVICES = {AVT, RCS, CM};
    static final String DESCRIPTION_PATH = "/dlna/device.xml";

    private static final String XML_TYPE = "text/xml; charset=\"utf-8\"";
    private static final String XML_HEAD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n";
    private static final String NOT_IMPL = "NOT_IMPLEMENTED";

    /** UPnP error answered as a SOAP fault. */
    static final class Fault extends Exception {
        final int code;

        Fault(int code, String description) {
            super(description);
            this.code = code;
        }
    }

    private static final class Subscription {
        final String sid = "uuid:" + UUID.randomUUID();
        final String service;
        final List<URL> callbacks;
        volatile long expiresAt;
        final String ip;
        long seq;
        int failures;
        /** Events waiting to go out, oldest first; guarded by this. */
        final ArrayDeque<String> pending = new ArrayDeque<String>();
        boolean sending;

        Subscription(String service, List<URL> callbacks, String ip) {
            this.service = service;
            this.callbacks = callbacks;
            this.ip = ip;
        }
    }

    private static final int MAX_SUBSCRIPTIONS = 32;
    private static final int MAX_SUBSCRIPTIONS_PER_IP = 6;      // a controller takes one per service
    private static final int MAX_CALLBACKS = 3;
    private static final int MAX_PENDING_EVENTS = 16;
    /** All event deliveries share these few threads; each subscriber still gets its events in order. */
    private final ThreadPoolExecutor notifier = new ThreadPoolExecutor(4, 4, 20, TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(MAX_SUBSCRIPTIONS));

    private final String udn;
    private final Player player = Player.I;
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<String, Subscription>();

    Dlna(String uuid) {
        this.udn = "uuid:" + uuid;
        notifier.allowCoreThreadTimeOut(true);
        player.addListener(this);
    }

    void shutdown() {
        player.removeListener(this);
        notifier.shutdownNow();
        subscriptions.clear();
    }

    String udn() {
        return udn;
    }

    // ------------------------------------------------------------- HTTP entry

    /** @return true when the path belongs to DLNA and was answered. */
    boolean handle(HttpServer.Request rq, HttpServer.Response rs) throws Exception {
        String p = rq.path;
        if (!p.startsWith("/dlna/")) return false;
        if (p.equals(DESCRIPTION_PATH)) {
            rs.text(200, XML_TYPE, description());
        } else if (p.equals("/dlna/AVTransport.xml")) {
            rs.text(200, XML_TYPE, Scpd.AVTRANSPORT);
        } else if (p.equals("/dlna/RenderingControl.xml")) {
            rs.text(200, XML_TYPE, Scpd.RENDERING_CONTROL);
        } else if (p.equals("/dlna/ConnectionManager.xml")) {
            rs.text(200, XML_TYPE, Scpd.CONNECTION_MANAGER);
        } else if (p.startsWith("/dlna/control/")) {
            String service = serviceFor(p.substring("/dlna/control/".length()));
            if (service == null) return false;
            if (!"POST".equals(rq.method)) {
                rs.text(405, "text/plain", "POST only");
                return true;
            }
            control(service, rq, rs);
        } else if (p.startsWith("/dlna/event/")) {
            String service = serviceFor(p.substring("/dlna/event/".length()));
            if (service == null) return false;
            event(service, rq, rs);
        } else {
            return false;
        }
        return true;
    }

    private static String serviceFor(String name) {
        if (name.equals("AVTransport")) return AVT;
        if (name.equals("RenderingControl")) return RCS;
        if (name.equals("ConnectionManager")) return CM;
        return null;
    }

    private String description() {
        StringBuilder sb = new StringBuilder(2048);
        sb.append(XML_HEAD);
        sb.append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">\n");
        sb.append("<specVersion><major>1</major><minor>0</minor></specVersion>\n<device>\n");
        sb.append("<deviceType>").append(DEVICE_TYPE).append("</deviceType>\n");
        sb.append("<friendlyName>").append(Net.xml(Config.FRIENDLY_NAME)).append("</friendlyName>\n");
        sb.append("<manufacturer>OpenCast</manufacturer>\n");
        sb.append("<modelDescription>OpenCast DLNA media renderer</modelDescription>\n");
        sb.append("<modelName>OpenCast</modelName>\n");
        sb.append("<modelNumber>").append(Config.VERSION).append("</modelNumber>\n");
        sb.append("<serialNumber>").append(udn.substring(5, 13)).append("</serialNumber>\n");
        sb.append("<UDN>").append(udn).append("</UDN>\n");
        sb.append("<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>\n");
        sb.append("<iconList><icon><mimetype>image/png</mimetype><width>192</width><height>192</height>"
                + "<depth>32</depth><url>/dlna/icon.png</url></icon></iconList>\n");
        sb.append("<serviceList>\n");
        for (String s : new String[]{"AVTransport", "RenderingControl", "ConnectionManager"}) {
            sb.append("<service><serviceType>urn:schemas-upnp-org:service:").append(s).append(":1</serviceType>")
                    .append("<serviceId>urn:upnp-org:serviceId:").append(s).append("</serviceId>")
                    .append("<SCPDURL>/dlna/").append(s).append(".xml</SCPDURL>")
                    .append("<controlURL>/dlna/control/").append(s).append("</controlURL>")
                    .append("<eventSubURL>/dlna/event/").append(s).append("</eventSubURL></service>\n");
        }
        sb.append("</serviceList>\n");
        sb.append("<presentationURL>/</presentationURL>\n");
        sb.append("</device>\n</root>\n");
        return sb.toString();
    }

    // ------------------------------------------------------------------- SOAP

    private void control(String service, HttpServer.Request rq, HttpServer.Response rs) throws Exception {
        rs.headers.put("EXT", "");
        String action = null;
        try {
            if (rq.header("soapaction") == null) {     // every UPnP controller sends it; a web form cannot
                throw new HttpServer.HttpError(400, "SOAPACTION header is required");
            }
            byte[] body = rq.bodyBytes(512 * 1024);
            Map<String, String> args = new LinkedHashMap<String, String>();
            action = parseSoap(body, args);
            if (action == null) {
                String header = rq.header("soapaction");
                if (header == null || header.indexOf('#') < 0) throw new Fault(401, "Invalid Action");
                action = header.substring(header.indexOf('#') + 1).replace("\"", "").trim();
            }
            Map<String, String> out = new LinkedHashMap<String, String>();
            if (AVT.equals(service)) avTransport(action, args, out);
            else if (RCS.equals(service)) renderingControl(action, args, out);
            else connectionManager(action, args, out);
            StringBuilder sb = new StringBuilder(512);
            sb.append(XML_HEAD).append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
                    .append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
                    .append("<u:").append(action).append("Response xmlns:u=\"").append(service).append("\">");
            for (Map.Entry<String, String> e : out.entrySet()) {
                sb.append('<').append(e.getKey()).append('>').append(Net.xml(e.getValue()))
                        .append("</").append(e.getKey()).append('>');
            }
            sb.append("</u:").append(action).append("Response></s:Body></s:Envelope>");
            rs.text(200, XML_TYPE, sb.toString());
        } catch (Fault f) {
            Log.i(TAG, "fault " + f.code + " " + f.getMessage() + " for " + action + " from " + rq.remoteIp);
            rs.text(500, XML_TYPE, XML_HEAD
                    + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                    + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><s:Fault>"
                    + "<faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>"
                    + "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>" + f.code + "</errorCode>"
                    + "<errorDescription>" + Net.xml(f.getMessage()) + "</errorDescription></UPnPError>"
                    + "</detail></s:Fault></s:Body></s:Envelope>");
        }
    }

    /** @return the action name (first element inside Body); its child elements go to args. */
    private static String parseSoap(byte[] body, Map<String, String> args) throws Fault {
        try {
            XmlPullParser x = Xml.newPullParser();
            x.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            x.setInput(new ByteArrayInputStream(body), null);
            String action = null;
            boolean inBody = false;
            int actionDepth = -1;
            for (int ev = x.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = x.next()) {
                if (ev != XmlPullParser.START_TAG) continue;
                if (!inBody) {
                    if ("Body".equals(x.getName())) inBody = true;
                } else if (action == null) {
                    action = x.getName();
                    actionDepth = x.getDepth();
                } else if (x.getDepth() == actionDepth + 1) {
                    String name = x.getName();
                    args.put(name, readText(x));
                }
            }
            return action;
        } catch (Exception e) {
            throw new Fault(402, "Invalid Args (unparsable request)");
        }
    }

    /** Text of the current element, including any nested markup flattened to text. */
    private static String readText(XmlPullParser x) throws Exception {
        StringBuilder sb = new StringBuilder();
        int depth = 1;
        while (depth > 0) {
            int ev = x.next();
            if (ev == XmlPullParser.TEXT) sb.append(x.getText());
            else if (ev == XmlPullParser.START_TAG) depth++;
            else if (ev == XmlPullParser.END_TAG) depth--;
            else if (ev == XmlPullParser.END_DOCUMENT) break;
        }
        return sb.toString().trim();
    }

    private static String need(Map<String, String> args, String name) throws Fault {
        String v = args.get(name);
        if (v == null) throw new Fault(402, "Invalid Args (missing " + name + ")");
        return v;
    }

    private static void instance(Map<String, String> args) throws Fault {
        if (!"0".equals(need(args, "InstanceID").trim())) throw new Fault(718, "Invalid InstanceID");
    }

    static String hms(long ms) {
        long s = Math.max(0, ms) / 1000;
        return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
    }

    /** "H:MM:SS", "MM:SS", "SS" with optional ".fraction" to milliseconds; -1 when malformed. */
    static long parseTime(String t) {
        try {
            String[] parts = t.trim().split(":");
            if (parts.length == 0 || parts.length > 3) return -1;
            double total = 0;
            for (String part : parts) {
                double v = Double.parseDouble(part);
                if (v < 0) return -1;
                total = total * 60 + v;
            }
            return Math.round(total * 1000);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static String actions(Player.Snapshot s) {
        boolean seekable = s.durationMs > 0 && !s.live && !"image".equals(s.kind);
        if (Player.PLAYING.equals(s.state)) return seekable ? "Pause,Stop,Seek" : "Pause,Stop";
        if (Player.PAUSED.equals(s.state)) return seekable ? "Play,Stop,Seek" : "Play,Stop";
        if (Player.TRANSITIONING.equals(s.state)) return "Stop";
        if (Player.STOPPED.equals(s.state)) return "Play";
        return "";
    }

    private Player.Media mediaFrom(String uri, String meta, String source) {
        Player.Media m = new Player.Media();
        m.uri = uri;
        m.meta = meta == null ? "" : meta;
        m.source = source;
        parseDidl(m);
        if (m.kind.isEmpty()) m.kind = Media.kindFor(m.mime, uri);
        return m;
    }

    /** Pulls title, upnp:class and the res MIME type out of DIDL-Lite metadata (best effort). */
    private static void parseDidl(Player.Media m) {
        if (m.meta.trim().isEmpty()) return;
        try {
            XmlPullParser x = Xml.newPullParser();
            x.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            x.setInput(new StringReader(m.meta));
            String upnpClass = "";
            for (int ev = x.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = x.next()) {
                if (ev != XmlPullParser.START_TAG) continue;
                String name = x.getName();
                if ("title".equals(name) && m.title.isEmpty()) {
                    m.title = readText(x);
                } else if ("class".equals(name)) {
                    upnpClass = readText(x);
                } else if ("res".equals(name) && m.mime.isEmpty()) {
                    String pi = x.getAttributeValue(null, "protocolInfo");
                    if (pi != null) {
                        String[] f = pi.split(":");
                        if (f.length >= 3 && !f[2].equals("*")) m.mime = f[2].toLowerCase(Locale.US);
                    }
                }
            }
            if (upnpClass.contains("imageItem")) m.kind = "image";
            else if (upnpClass.contains("audioItem")) m.kind = "audio";
            else if (upnpClass.contains("videoItem")) m.kind = "video";
        } catch (Exception e) {
            Log.d(TAG, "metadata not parsed: " + e);
        }
    }

    private void avTransport(String action, Map<String, String> a, Map<String, String> out) throws Fault {
        Player.Snapshot s = player.snapshot();
        if ("SetAVTransportURI".equals(action)) {
            instance(a);
            String uri = need(a, "CurrentURI").trim();
            String meta = a.get("CurrentURIMetaData");
            if (uri.isEmpty()) {
                player.stop();
                return;
            }
            String lower = uri.toLowerCase(Locale.US);
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
                throw new Fault(716, "Resource not found (only http and https URIs are supported)");
            }
            if (Net.isLocalOnly(uri)) throw new Fault(716, "Resource not found (not a network address)");
            Log.i(TAG, "SetAVTransportURI " + uri);
            player.setMedia(mediaFrom(uri, meta, "dlna"));
        } else if ("SetNextAVTransportURI".equals(action)) {
            instance(a);
            String uri = need(a, "NextURI").trim();
            String lower = uri.toLowerCase(Locale.US);
            if (!uri.isEmpty() && (!lower.startsWith("http://") && !lower.startsWith("https://")
                    || Net.isLocalOnly(uri))) {
                throw new Fault(716, "Resource not found (only http and https URIs are supported)");
            }
            player.setNext(uri.isEmpty() ? null : mediaFrom(uri, a.get("NextURIMetaData"), "dlna"));
        } else if ("Play".equals(action)) {
            instance(a);
            String speed = a.get("Speed");
            if (speed != null && !speed.trim().isEmpty() && !speed.trim().equals("1")) {
                throw new Fault(717, "Play speed not supported");
            }
            if (player.lostToMirroring()) throw new Fault(701, "Transition not available (screen mirroring took over)");
            if (!player.play()) throw new Fault(702, "No contents");
        } else if ("Pause".equals(action)) {
            instance(a);
            if (!player.pause()) throw new Fault(701, "Transition not available");
        } else if ("Stop".equals(action)) {
            instance(a);
            player.stop();
        } else if ("Seek".equals(action)) {
            instance(a);
            String unit = need(a, "Unit").trim();
            String target = need(a, "Target").trim();
            long ms;
            if ("REL_TIME".equals(unit) || "ABS_TIME".equals(unit)) {
                ms = parseTime(target);
                if (ms < 0) throw new Fault(711, "Illegal seek target");
            } else if ("TRACK_NR".equals(unit)) {
                if (!"1".equals(target) && !"0".equals(target)) throw new Fault(711, "Illegal seek target");
                ms = 0;
            } else {
                throw new Fault(710, "Seek mode not supported");
            }
            if (s.media == null) throw new Fault(702, "No contents");
            if (s.durationMs > 0 && ms > s.durationMs + 1000) throw new Fault(711, "Illegal seek target");
            if (!player.seekTo(ms)) throw new Fault(701, "Transition not available (this media cannot seek)");
        } else if ("GetTransportInfo".equals(action)) {
            instance(a);
            out.put("CurrentTransportState", s.state);
            out.put("CurrentTransportStatus", s.status);
            out.put("CurrentSpeed", "1");
        } else if ("GetPositionInfo".equals(action)) {
            instance(a);
            boolean has = s.media != null;
            out.put("Track", has ? "1" : "0");
            out.put("TrackDuration", hms(s.durationMs));
            out.put("TrackMetaData", has ? s.media.meta : "");
            out.put("TrackURI", has ? s.media.uri : "");
            out.put("RelTime", hms(s.positionMs));
            out.put("AbsTime", hms(s.positionMs));
            out.put("RelCount", "2147483647");
            out.put("AbsCount", "2147483647");
        } else if ("GetMediaInfo".equals(action)) {
            instance(a);
            boolean has = s.media != null;
            out.put("NrTracks", has ? "1" : "0");
            out.put("MediaDuration", hms(s.durationMs));
            out.put("CurrentURI", has ? s.media.uri : "");
            out.put("CurrentURIMetaData", has ? s.media.meta : "");
            out.put("NextURI", s.next == null ? "" : s.next.uri);
            out.put("NextURIMetaData", s.next == null ? "" : s.next.meta);
            out.put("PlayMedium", has ? "NETWORK" : "NONE");
            out.put("RecordMedium", NOT_IMPL);
            out.put("WriteStatus", NOT_IMPL);
        } else if ("GetDeviceCapabilities".equals(action)) {
            instance(a);
            out.put("PlayMedia", "NETWORK");
            out.put("RecMedia", NOT_IMPL);
            out.put("RecQualityModes", NOT_IMPL);
        } else if ("GetTransportSettings".equals(action)) {
            instance(a);
            out.put("PlayMode", "NORMAL");
            out.put("RecQualityMode", NOT_IMPL);
        } else if ("GetCurrentTransportActions".equals(action)) {
            instance(a);
            out.put("Actions", actions(s));
        } else if ("SetPlayMode".equals(action)) {
            instance(a);
            if (!"NORMAL".equals(need(a, "NewPlayMode").trim())) throw new Fault(712, "Play mode not supported");
        } else if ("Next".equals(action) || "Previous".equals(action)) {
            instance(a);
            throw new Fault(711, "Illegal seek target (single track)");
        } else {
            throw new Fault(401, "Invalid Action");
        }
    }

    private void renderingControl(String action, Map<String, String> a, Map<String, String> out) throws Fault {
        if ("GetVolume".equals(action)) {
            instance(a);
            out.put("CurrentVolume", String.valueOf(player.volume()));
        } else if ("SetVolume".equals(action)) {
            instance(a);
            int v;
            try {
                v = Integer.parseInt(need(a, "DesiredVolume").trim());
            } catch (NumberFormatException e) {
                throw new Fault(402, "Invalid Args (DesiredVolume)");
            }
            if (v < 0 || v > 100) throw new Fault(601, "Argument Value Out of Range");
            player.setVolume(v);
        } else if ("GetMute".equals(action)) {
            instance(a);
            out.put("CurrentMute", player.muted() ? "1" : "0");
        } else if ("SetMute".equals(action)) {
            instance(a);
            String v = need(a, "DesiredMute").trim().toLowerCase(Locale.US);
            boolean on = v.equals("1") || v.equals("true") || v.equals("yes");
            if (!on && !v.equals("0") && !v.equals("false") && !v.equals("no")) {
                throw new Fault(402, "Invalid Args (DesiredMute)");
            }
            player.setMuted(on);
        } else if ("ListPresets".equals(action)) {
            instance(a);
            out.put("CurrentPresetNameList", "FactoryDefaults");
        } else if ("SelectPreset".equals(action)) {
            instance(a);
            if (!"FactoryDefaults".equals(need(a, "PresetName").trim())) throw new Fault(701, "Invalid Name");
        } else {
            throw new Fault(401, "Invalid Action");
        }
    }

    private void connectionManager(String action, Map<String, String> a, Map<String, String> out) throws Fault {
        if ("GetProtocolInfo".equals(action)) {
            out.put("Source", "");
            out.put("Sink", Scpd.SINK_PROTOCOL_INFO);
        } else if ("GetCurrentConnectionIDs".equals(action)) {
            out.put("ConnectionIDs", "0");
        } else if ("GetCurrentConnectionInfo".equals(action)) {
            if (!"0".equals(need(a, "ConnectionID").trim())) throw new Fault(706, "Invalid connection reference");
            out.put("RcsID", "0");
            out.put("AVTransportID", "0");
            out.put("ProtocolInfo", "");
            out.put("PeerConnectionManager", "");
            out.put("PeerConnectionID", "-1");
            out.put("Direction", "Input");
            out.put("Status", "OK");
        } else {
            throw new Fault(401, "Invalid Action");
        }
    }

    // ------------------------------------------------------------------- GENA

    private void event(String service, HttpServer.Request rq, HttpServer.Response rs) throws Exception {
        prune();
        String sid = rq.header("sid");
        if ("SUBSCRIBE".equals(rq.method)) {
            int timeout = timeoutSeconds(rq.header("timeout"));
            Subscription sub;
            boolean fresh = false;
            if (sid != null && !sid.isEmpty()) {                      // renewal
                if (rq.header("nt") != null || rq.header("callback") != null) {
                    rs.send(400, null, null);
                    return;
                }
                sub = subscriptions.get(sid.trim());
                if (sub == null || !sub.service.equals(service)) {
                    rs.send(412, null, null);
                    return;
                }
            } else {
                String nt = rq.header("nt");
                List<URL> callbacks = parseCallbacks(rq.header("callback"));
                if (nt == null || !nt.trim().equals("upnp:event") || callbacks.isEmpty()) {
                    rs.send(412, null, null);
                    return;
                }
                int total = 0, fromThisIp = 0;
                for (Subscription s : subscriptions.values()) {
                    total++;
                    if (s.ip.equals(rq.remoteIp)) fromThisIp++;
                }
                if (total >= MAX_SUBSCRIPTIONS || fromThisIp >= MAX_SUBSCRIPTIONS_PER_IP) {
                    rs.send(503, null, null);                      // "unable to accept subscription"
                    return;
                }
                sub = new Subscription(service, callbacks, rq.remoteIp);
                fresh = true;
            }
            sub.expiresAt = System.currentTimeMillis() + timeout * 1000L;
            rs.headers.put("SID", sub.sid);
            rs.headers.put("TIMEOUT", "Second-" + timeout);
            rs.send(200, null, null);
            if (fresh) {
                subscriptions.put(sub.sid, sub);           // after the answer: the subscriber knows its SID now
                Log.i(TAG, "subscribed " + service.split(":")[3] + " -> " + sub.callbacks.get(0));
                notify(sub, initialProperties(service));
            }
        } else if ("UNSUBSCRIBE".equals(rq.method)) {
            Subscription sub = sid == null ? null : subscriptions.remove(sid.trim());
            if (sub == null) {
                rs.send(412, null, null);
                return;
            }
            rs.send(200, null, null);
        } else {
            rs.send(405, null, null);
        }
    }

    private static int timeoutSeconds(String header) {
        int t = 1800;
        if (header != null) {
            String h = header.trim().toLowerCase(Locale.US);
            if (h.startsWith("second-")) {
                try {
                    t = Integer.parseInt(h.substring(7).trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return Math.max(60, Math.min(t, 3600));
    }

    private static List<URL> parseCallbacks(String header) {
        List<URL> urls = new ArrayList<URL>();
        if (header == null) return urls;
        int i = 0;
        while (true) {
            int lt = header.indexOf('<', i);
            int gt = lt < 0 ? -1 : header.indexOf('>', lt);
            if (lt < 0 || gt < 0) break;
            try {
                URL u = new URL(header.substring(lt + 1, gt).trim());
                if ("http".equals(u.getProtocol()) && urls.size() < MAX_CALLBACKS) urls.add(u);
            } catch (Exception ignored) {
            }
            i = gt + 1;
        }
        return urls;
    }

    private void prune() {
        long now = System.currentTimeMillis();
        for (Subscription s : subscriptions.values()) {
            if (s.expiresAt < now) subscriptions.remove(s.sid);
        }
    }

    private Map<String, String> initialProperties(String service) {
        Map<String, String> p = new LinkedHashMap<String, String>();
        if (AVT.equals(service)) {
            p.put("LastChange", avtLastChange());
        } else if (RCS.equals(service)) {
            p.put("LastChange", rcsLastChange());
        } else {
            p.put("SourceProtocolInfo", "");
            p.put("SinkProtocolInfo", Scpd.SINK_PROTOCOL_INFO);
            p.put("CurrentConnectionIDs", "0");
        }
        return p;
    }

    private static void var(StringBuilder sb, String name, String value) {
        sb.append('<').append(name).append(" val=\"").append(Net.xml(value)).append("\"/>");
    }

    private String avtLastChange() {
        Player.Snapshot s = player.snapshot();
        boolean has = s.media != null;
        StringBuilder sb = new StringBuilder(1024);
        sb.append("<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\"><InstanceID val=\"0\">");
        var(sb, "TransportState", s.state);
        var(sb, "TransportStatus", s.status);
        var(sb, "TransportPlaySpeed", "1");
        var(sb, "CurrentPlayMode", "NORMAL");
        var(sb, "NumberOfTracks", has ? "1" : "0");
        var(sb, "CurrentTrack", has ? "1" : "0");
        var(sb, "CurrentTrackDuration", hms(s.durationMs));
        var(sb, "CurrentMediaDuration", hms(s.durationMs));
        var(sb, "AVTransportURI", has ? s.media.uri : "");
        var(sb, "AVTransportURIMetaData", has ? s.media.meta : "");
        var(sb, "CurrentTrackURI", has ? s.media.uri : "");
        var(sb, "CurrentTrackMetaData", has ? s.media.meta : "");
        var(sb, "PlaybackStorageMedium", has ? "NETWORK" : "NONE");
        var(sb, "CurrentTransportActions", actions(s));
        sb.append("</InstanceID></Event>");
        return sb.toString();
    }

    private String rcsLastChange() {
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\"><InstanceID val=\"0\">"
                + "<Volume channel=\"Master\" val=\"" + player.volume() + "\"/>"
                + "<Mute channel=\"Master\" val=\"" + (player.muted() ? "1" : "0") + "\"/>"
                + "<PresetNameList val=\"FactoryDefaults\"/>"
                + "</InstanceID></Event>";
    }

    @Override
    public synchronized void onPlayerChanged(boolean transport) {   // one at a time keeps events in order
        if (subscriptions.isEmpty()) return;
        prune();
        String service = transport ? AVT : RCS;
        Map<String, String> props = null;
        for (Subscription s : subscriptions.values()) {
            if (!s.service.equals(service)) continue;
            if (props == null) {
                props = new LinkedHashMap<String, String>();
                props.put("LastChange", transport ? avtLastChange() : rcsLastChange());
            }
            notify(s, props);
        }
    }

    private void notify(final Subscription sub, Map<String, String> props) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append(XML_HEAD).append("<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">");
        for (Map.Entry<String, String> e : props.entrySet()) {
            sb.append("<e:property><").append(e.getKey()).append('>').append(Net.xml(e.getValue()))
                    .append("</").append(e.getKey()).append("></e:property>");
        }
        sb.append("</e:propertyset>");
        final String body = sb.toString();
        synchronized (sub) {
            if (sub.pending.size() >= MAX_PENDING_EVENTS) sub.pending.pollFirst();   // newer state replaces it
            sub.pending.addLast(body);
            if (sub.sending) return;
            sub.sending = true;
        }
        try {
            notifier.execute(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        String next;
                        synchronized (sub) {
                            next = subscriptions.get(sub.sid) == sub ? sub.pending.pollFirst() : null;
                            if (next == null) {
                                sub.pending.clear();
                                sub.sending = false;
                                return;
                            }
                        }
                        try {
                            deliver(sub, next);
                        } catch (Throwable t) {
                            Log.w(TAG, "event delivery failed: " + t);
                        }
                    }
                }
            });
        } catch (Throwable busy) {                // all threads busy and the queue full, or shut down
            synchronized (sub) {
                sub.pending.clear();
                sub.sending = false;
            }
        }
    }

    private void deliver(Subscription sub, String body) {
        long seq = sub.seq++;
        if (sub.seq > 0xffffffffL) sub.seq = 1;
        for (URL u : sub.callbacks) {
            Socket sock = new Socket();
            try {
                byte[] payload = body.getBytes("UTF-8");
                int port = u.getPort() < 0 ? 80 : u.getPort();
                sock.connect(new InetSocketAddress(u.getHost(), port), 3000);
                sock.setSoTimeout(5000);
                String path = u.getFile().isEmpty() ? "/" : u.getFile();
                String head = "NOTIFY " + path + " HTTP/1.1\r\n"
                        + "HOST: " + u.getHost() + ":" + port + "\r\n"
                        + "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n"
                        + "NT: upnp:event\r\n"
                        + "NTS: upnp:propchange\r\n"
                        + "SID: " + sub.sid + "\r\n"
                        + "SEQ: " + seq + "\r\n"
                        + "CONTENT-LENGTH: " + payload.length + "\r\n"
                        + "CONNECTION: close\r\n\r\n";
                OutputStream out = sock.getOutputStream();
                out.write(head.getBytes("UTF-8"));
                out.write(payload);
                out.flush();
                InputStream in = sock.getInputStream();
                String status = HttpServer.readLine(in);
                sub.failures = 0;
                if (status != null && status.contains(" 412")) {        // subscriber forgot us
                    subscriptions.remove(sub.sid);
                }
                return;
            } catch (Exception e) {
                Log.d(TAG, "event to " + u + " failed: " + e);
            } finally {
                try {
                    sock.close();
                } catch (Exception ignored) {
                }
            }
        }
        if (++sub.failures >= 3) {
            Log.i(TAG, "dropping unreachable subscriber " + sub.callbacks.get(0));
            subscriptions.remove(sub.sid);
        }
    }
}
